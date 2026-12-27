package com.safemesh.app.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import androidx.core.location.LocationCompat
import androidx.core.location.LocationManagerCompat
import com.safemesh.app.data.newBoundedDaemonExecutor
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class LocationCaptureIssue {
    NONE,
    PERMISSION_DENIED,
    GPS_DISABLED,
    TIMEOUT,
    UNAVAILABLE,
}

data class CapturedSosLocation(
    val locationStatus: String, // "live_gps" | "last_known" | "unavailable"
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracyMeters: Double? = null,
    val recordedAtIso: String? = null,
    val issue: LocationCaptureIssue = LocationCaptureIssue.NONE,
    val statusMessage: String,
)

data class LocationFixSample(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double?,
    val recordedAtEpochMs: Long,
    val isMock: Boolean,
)

/**
 * Pure location freshness classifier ensuring:
 * 1. Fresh GPS fixes (`live_gps`) are strictly bounded in age (`<= MAX_LIVE_GPS_AGE_MS`).
 * 2. Stale or fallback fixes are strictly classified as `last_known` with their authentic timestamp.
 * 3. Mock fixes, invalid coordinates, and invalid timestamps are never fabricated or trusted.
 */
object SosLocationClassifier {
    const val MAX_LIVE_GPS_AGE_MS = 60_000L
    const val MAX_FUTURE_SKEW_MS = 30_000L

    fun isValidFix(fix: LocationFixSample?, nowMs: Long): Boolean {
        if (fix == null || fix.isMock) return false
        if (!fix.latitude.isFinite() || !fix.longitude.isFinite()) return false
        if (fix.latitude < -90.0 || fix.latitude > 90.0) return false
        if (fix.longitude < -180.0 || fix.longitude > 180.0) return false
        if (fix.accuracyMeters != null && (!fix.accuracyMeters.isFinite() || fix.accuracyMeters < 0.0)) {
            return false
        }
        if (fix.recordedAtEpochMs <= 0L || fix.recordedAtEpochMs > nowMs + MAX_FUTURE_SKEW_MS) {
            return false
        }
        return true
    }

    fun classify(
        freshAttemptFix: LocationFixSample?,
        lastKnownFallbackFix: LocationFixSample?,
        nowMs: Long,
    ): CapturedSosLocation {
        if (isValidFix(freshAttemptFix, nowMs)) {
            val fix = freshAttemptFix!!
            val ageMs = nowMs - fix.recordedAtEpochMs
            val recordedIso = Instant.ofEpochMilli(fix.recordedAtEpochMs).toString()
            return if (ageMs <= MAX_LIVE_GPS_AGE_MS) {
                CapturedSosLocation(
                    locationStatus = "live_gps",
                    latitude = fix.latitude,
                    longitude = fix.longitude,
                    accuracyMeters = fix.accuracyMeters,
                    recordedAtIso = recordedIso,
                    issue = LocationCaptureIssue.NONE,
                    statusMessage = "Live GPS coordinates captured.",
                )
            } else {
                // Provider returned a cached fix older than freshness threshold; never label live_gps.
                CapturedSosLocation(
                    locationStatus = "last_known",
                    latitude = fix.latitude,
                    longitude = fix.longitude,
                    accuracyMeters = fix.accuracyMeters,
                    recordedAtIso = recordedIso,
                    issue = LocationCaptureIssue.TIMEOUT,
                    statusMessage = "Fresh GPS fix stale; using last known location timestamp.",
                )
            }
        }

        if (isValidFix(lastKnownFallbackFix, nowMs)) {
            val fix = lastKnownFallbackFix!!
            return CapturedSosLocation(
                locationStatus = "last_known",
                latitude = fix.latitude,
                longitude = fix.longitude,
                accuracyMeters = fix.accuracyMeters,
                recordedAtIso = Instant.ofEpochMilli(fix.recordedAtEpochMs).toString(),
                issue = LocationCaptureIssue.TIMEOUT,
                statusMessage = "Fresh GPS timed out; using device last known location.",
            )
        }

        return CapturedSosLocation(
            locationStatus = "unavailable",
            issue = LocationCaptureIssue.TIMEOUT,
            statusMessage = "GPS fix timed out; dispatching SOS without coordinates.",
        )
    }
}

interface SosLocationProvider {
    fun hasAnyLocationPermission(): Boolean
    fun isLocationEnabled(): Boolean = true
    fun captureFreshOrFallbackLocation(timeoutMs: Long = 8_000L): CapturedSosLocation
    fun shutdown() = Unit
}

data class LocationPermissionState(
    val fineGranted: Boolean,
    val coarseGranted: Boolean,
) {
    val anyGranted: Boolean get() = fineGranted || coarseGranted
}

interface CancellableLocationRequest {
    fun cancel()
}

interface SosLocationBackend {
    fun permissionState(): LocationPermissionState
    fun isLocationServiceAvailable(): Boolean
    fun isLocationEnabled(): Boolean
    fun enabledProviders(permissionState: LocationPermissionState): List<String>
    fun requestSingleFix(
        provider: String,
        onResult: (LocationFixSample?) -> Unit,
    ): CancellableLocationRequest
    fun getLastKnownFix(provider: String): LocationFixSample?
    fun shutdown() = Unit
}

/**
 * Captures genuine device coordinates across enabled Android location providers with a bounded
 * fresh-fix window (`8_000 ms` max). Never synthesizes or returns mock/fabricated coordinates.
 *
 * Strategy:
 * - Queries all enabled and permitted providers (`GPS`, `FUSED`, `NETWORK`) concurrently.
 * - Immediately accepts a valid fresh `GPS` fix or a high-accuracy fresh fix (`<= GOOD_ACCURACY_METERS`).
 * - If a coarser fresh fix (e.g. `NETWORK`) arrives first, allows a short bounded grace window
 *   for `GPS` / better accuracy before completing with the best fresh fix obtained.
 * - Guarantees single completion and cancels all outstanding provider requests on completion or timeout.
 */
class MultiProviderSosLocationProvider(
    private val backend: SosLocationBackend,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    private val highAccuracyGraceMs: Long = DEFAULT_HIGH_ACCURACY_GRACE_MS,
) : SosLocationProvider {

    override fun hasAnyLocationPermission(): Boolean = backend.permissionState().anyGranted

    override fun isLocationEnabled(): Boolean = backend.isLocationEnabled()

    override fun shutdown() {
        backend.shutdown()
    }

    override fun captureFreshOrFallbackLocation(timeoutMs: Long): CapturedSosLocation {
        val perms = backend.permissionState()
        if (!perms.anyGranted) {
            return CapturedSosLocation(
                locationStatus = "unavailable",
                issue = LocationCaptureIssue.PERMISSION_DENIED,
                statusMessage = "Location permission denied; dispatching SOS without coordinates.",
            )
        }

        if (!backend.isLocationServiceAvailable()) {
            return CapturedSosLocation(
                locationStatus = "unavailable",
                issue = LocationCaptureIssue.UNAVAILABLE,
                statusMessage = "Location service unavailable; dispatching SOS without coordinates.",
            )
        }

        if (!backend.isLocationEnabled()) {
            return CapturedSosLocation(
                locationStatus = "unavailable",
                issue = LocationCaptureIssue.GPS_DISABLED,
                statusMessage = "Device location / GPS is turned off; dispatching SOS without coordinates.",
            )
        }

        val providers = backend.enabledProviders(perms).distinct()
        if (providers.isEmpty()) {
            return CapturedSosLocation(
                locationStatus = "unavailable",
                issue = LocationCaptureIssue.GPS_DISABLED,
                statusMessage = "No location provider is enabled; dispatching SOS without coordinates.",
            )
        }

        val boundedTimeoutMs = timeoutMs.coerceAtLeast(1L)
        val boundedGraceMs = highAccuracyGraceMs.coerceIn(0L, boundedTimeoutMs)
        val captureResult = collectBestProviderResult(providers, boundedTimeoutMs, boundedGraceMs)
        val nowMs = nowMsProvider()

        val lastKnown = if (captureResult.bestFreshFix == null) {
            findAuthenticLastKnown(providers, nowMs, captureResult.staleCandidateFix)
        } else {
            null
        }

        return SosLocationClassifier.classify(
            freshAttemptFix = captureResult.bestFreshFix,
            lastKnownFallbackFix = lastKnown,
            nowMs = nowMs,
        )
    }

    private data class ProviderCallbackEvent(
        val provider: String,
        val fix: LocationFixSample?,
        val receivedAtMs: Long,
    )

    private data class CollectionOutcome(
        val bestFreshFix: LocationFixSample?,
        val staleCandidateFix: LocationFixSample?,
    )

    private fun collectBestProviderResult(
        providers: List<String>,
        timeoutMs: Long,
        graceMs: Long,
    ): CollectionOutcome {
        val completed = AtomicBoolean(false)
        val pendingCount = AtomicInteger(providers.size)
        val eventQueue = LinkedBlockingQueue<ProviderCallbackEvent>()
        val activeRequests = mutableListOf<CancellableLocationRequest>()

        fun cancelAllRequests() {
            if (completed.compareAndSet(false, true)) {
                activeRequests.forEach { req -> runCatching { req.cancel() } }
            } else {
                activeRequests.forEach { req -> runCatching { req.cancel() } }
            }
        }

        try {
            for (provider in providers) {
                val callbackFired = AtomicBoolean(false)
                val req = runCatching {
                    backend.requestSingleFix(provider) { sample ->
                        if (completed.get() || !callbackFired.compareAndSet(false, true)) {
                            return@requestSingleFix
                        }
                        eventQueue.offer(
                            ProviderCallbackEvent(
                                provider = provider,
                                fix = sample,
                                receivedAtMs = nowMsProvider(),
                            ),
                        )
                    }
                }.getOrNull()

                if (req != null) {
                    activeRequests.add(req)
                } else {
                    pendingCount.decrementAndGet()
                }
            }

            if (activeRequests.isEmpty()) {
                return CollectionOutcome(bestFreshFix = null, staleCandidateFix = null)
            }

            val startMs = nowMsProvider()
            val hardDeadlineMs = startMs + timeoutMs
            var waitUntilMs = hardDeadlineMs
            var bestFreshFix: LocationFixSample? = null
            var staleCandidateFix: LocationFixSample? = null

            while (pendingCount.get() > 0) {
                val remainingMs = waitUntilMs - nowMsProvider()
                if (remainingMs <= 0L) {
                    break
                }

                val event = eventQueue.poll(remainingMs, TimeUnit.MILLISECONDS) ?: break
                pendingCount.decrementAndGet()

                val sample = event.fix
                val sampleNowMs = event.receivedAtMs
                if (SosLocationClassifier.isValidFix(sample, sampleNowMs)) {
                    val validSample = sample!!
                    val ageMs = sampleNowMs - validSample.recordedAtEpochMs
                    if (ageMs <= SosLocationClassifier.MAX_LIVE_GPS_AGE_MS) {
                        bestFreshFix = pickMoreAccurateFix(bestFreshFix, validSample)
                        if (isImmediatelyAcceptable(event.provider, validSample) || pendingCount.get() <= 0) {
                            break
                        }
                        val graceDeadlineMs = minOf(hardDeadlineMs, sampleNowMs + graceMs)
                        if (graceDeadlineMs < waitUntilMs) {
                            waitUntilMs = graceDeadlineMs
                        }
                    } else {
                        staleCandidateFix = pickNewerFix(staleCandidateFix, validSample)
                    }
                }
            }

            return CollectionOutcome(
                bestFreshFix = bestFreshFix,
                staleCandidateFix = staleCandidateFix,
            )
        } finally {
            cancelAllRequests()
        }
    }

    private fun isImmediatelyAcceptable(provider: String, fix: LocationFixSample): Boolean {
        if (provider == LocationManager.GPS_PROVIDER) return true
        val acc = fix.accuracyMeters
        return acc != null && acc <= GOOD_ACCURACY_METERS
    }

    private fun pickMoreAccurateFix(
        current: LocationFixSample?,
        candidate: LocationFixSample,
    ): LocationFixSample {
        if (current == null) return candidate
        val currentAcc = current.accuracyMeters ?: Double.MAX_VALUE
        val candidateAcc = candidate.accuracyMeters ?: Double.MAX_VALUE
        return if (candidateAcc < currentAcc) candidate else current
    }

    private fun pickNewerFix(
        current: LocationFixSample?,
        candidate: LocationFixSample,
    ): LocationFixSample {
        if (current == null) return candidate
        return if (candidate.recordedAtEpochMs > current.recordedAtEpochMs) candidate else current
    }

    private fun findAuthenticLastKnown(
        providers: List<String>,
        nowMs: Long,
        staleFreshAttempt: LocationFixSample?,
    ): LocationFixSample? {
        val candidates = mutableListOf<LocationFixSample>()
        if (SosLocationClassifier.isValidFix(staleFreshAttempt, nowMs)) {
            candidates.add(staleFreshAttempt!!)
        }
        for (provider in providers) {
            val sample = runCatching { backend.getLastKnownFix(provider) }.getOrNull()
            if (SosLocationClassifier.isValidFix(sample, nowMs)) {
                candidates.add(sample!!)
            }
        }
        return candidates.maxByOrNull { it.recordedAtEpochMs }
    }

    companion object {
        const val DEFAULT_HIGH_ACCURACY_GRACE_MS = 1_500L
        const val GOOD_ACCURACY_METERS = 25.0
    }
}

internal class AndroidLocationFixBackend(
    context: Context,
    private val callbackExecutor: ExecutorService = newBoundedDaemonExecutor(
        threadNamePrefix = "safemesh-loc-cb",
        workerCount = 3,
        queueCapacity = CALLBACK_QUEUE_CAPACITY,
    ),
) : SosLocationBackend {
    private val appContext = context.applicationContext
    private val isShutDown = AtomicBoolean(false)

    private fun locationManager(): LocationManager? =
        appContext.getSystemService(LocationManager::class.java)

    override fun permissionState(): LocationPermissionState {
        val fineGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        return LocationPermissionState(fineGranted = fineGranted, coarseGranted = coarseGranted)
    }

    override fun isLocationServiceAvailable(): Boolean = locationManager() != null

    override fun isLocationEnabled(): Boolean {
        val lm = locationManager() ?: return false
        return LocationManagerCompat.isLocationEnabled(lm)
    }

    override fun enabledProviders(permissionState: LocationPermissionState): List<String> {
        val lm = locationManager() ?: return emptyList()
        val candidates = mutableListOf<String>()
        if (permissionState.fineGranted &&
            runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
        ) {
            candidates.add(LocationManager.GPS_PROVIDER)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)
        ) {
            candidates.add(LocationManager.FUSED_PROVIDER)
        }
        if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
            candidates.add(LocationManager.NETWORK_PROVIDER)
        }
        return candidates
    }

    @SuppressLint("MissingPermission")
    override fun requestSingleFix(
        provider: String,
        onResult: (LocationFixSample?) -> Unit,
    ): CancellableLocationRequest {
        if (isShutDown.get() || callbackExecutor.isShutdown) {
            onResult(null)
            return object : CancellableLocationRequest {
                override fun cancel() = Unit
            }
        }
        val lm = locationManager() ?: run {
            onResult(null)
            return object : CancellableLocationRequest {
                override fun cancel() = Unit
            }
        }
        val cancelSignal = CancellationSignal()
        val delivered = AtomicBoolean(false)

        try {
            LocationManagerCompat.getCurrentLocation(
                lm,
                provider,
                cancelSignal,
                callbackExecutor,
            ) { loc ->
                if (delivered.compareAndSet(false, true)) {
                    if (isShutDown.get()) {
                        onResult(null)
                    } else {
                        onResult(loc?.toSample())
                    }
                }
            }
        } catch (_: Throwable) {
            cancelSignal.cancel()
            if (delivered.compareAndSet(false, true)) {
                onResult(null)
            }
        }

        return object : CancellableLocationRequest {
            override fun cancel() {
                cancelSignal.cancel()
            }
        }
    }

    override fun shutdown() {
        if (isShutDown.compareAndSet(false, true)) {
            callbackExecutor.shutdown()
        }
    }

    companion object {
        const val CALLBACK_QUEUE_CAPACITY = 6
    }

    @SuppressLint("MissingPermission")
    override fun getLastKnownFix(provider: String): LocationFixSample? {
        val lm = locationManager() ?: return null
        return runCatching { lm.getLastKnownLocation(provider) }
            .getOrNull()
            ?.toSample()
    }

    private fun Location.toSample(): LocationFixSample =
        LocationFixSample(
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = if (hasAccuracy()) accuracy.toDouble() else null,
            recordedAtEpochMs = time,
            isMock = LocationCompat.isMock(this),
        )
}

/**
 * Captures genuine device coordinates from Android [LocationManager] across enabled providers
 * within a bounded capture timeout. Never synthesizes or returns mock/fabricated coordinates.
 */
class AndroidSosLocationProvider(
    context: Context,
) : SosLocationProvider {
    private val delegate = MultiProviderSosLocationProvider(
        backend = AndroidLocationFixBackend(context),
    )

    override fun hasAnyLocationPermission(): Boolean = delegate.hasAnyLocationPermission()

    override fun isLocationEnabled(): Boolean = delegate.isLocationEnabled()

    override fun captureFreshOrFallbackLocation(timeoutMs: Long): CapturedSosLocation =
        delegate.captureFreshOrFallbackLocation(timeoutMs)

    override fun shutdown() {
        delegate.shutdown()
    }
}
