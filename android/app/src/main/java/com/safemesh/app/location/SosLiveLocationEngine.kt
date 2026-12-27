package com.safemesh.app.location

import com.safemesh.app.data.ActiveIncidentFetchResult
import com.safemesh.app.data.LocationUploadResult
import com.safemesh.app.data.LocationUploadSample
import com.safemesh.app.data.SosIncident
import java.util.concurrent.atomic.AtomicBoolean

data class LiveLocationTelemetry(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double?,
    val recordedAtEpochMs: Long,
    val isMock: Boolean,
    val speedMps: Double? = null,
    val headingDegrees: Double? = null,
    val batteryLevel: Int? = null,
)

interface LiveTrackingScheduler {
    fun executeAsync(task: () -> Unit)
    fun tryExecuteAsync(task: () -> Unit): Boolean {
        executeAsync(task)
        return true
    }
    fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask
}

interface CancellableScheduledTask {
    fun cancel()
}

interface LiveLocationGateway {
    fun hasValidSession(): Boolean
    fun currentUserId(): String?
    fun hasLocationPermission(): Boolean
    fun fetchVerifiedActiveIncident(): ActiveIncidentFetchResult
    fun uploadLocation(sample: LocationUploadSample): LocationUploadResult
    fun currentLastKnownFix(): LiveLocationTelemetry?
    fun startLocationUpdates(onFix: (LiveLocationTelemetry) -> Unit): Boolean
    fun stopLocationUpdates()
    fun onStopRequested(reason: StopTrackingReason)
}

enum class StopTrackingReason {
    EXPLICIT_STOP,
    UNAUTHENTICATED,
    PERMISSION_REVOKED,
    INACTIVE_INCIDENT,
    INCIDENT_MISMATCH,
    NO_PROVIDERS_OR_UNAVAILABLE,
    RETRY_LIMIT_EXCEEDED,
}

/**
 * Thread-safe registry for tracking registered location listeners across background
 * registration, engine stops, and service destruction without holding locks across
 * external system/network calls.
 */
class LocationListenerRegistry<L> {
    private val lock = Any()
    private val registered = LinkedHashSet<L>()
    private var closed = false

    fun isClosed(): Boolean = synchronized(lock) { closed }

    fun addIfOpen(listener: L): Boolean = synchronized(lock) {
        if (closed) return@synchronized false
        registered.add(listener)
        true
    }

    fun drainActive(): List<L> = synchronized(lock) {
        val snapshot = registered.toList()
        registered.clear()
        snapshot
    }

    fun closeAndDrain(): List<L> = synchronized(lock) {
        closed = true
        val snapshot = registered.toList()
        registered.clear()
        snapshot
    }
}

/**
 * Pure coordination helper deciding when the foreground location service may start,
 * avoiding duplicate starts for the same active incident and deferring start until
 * foreground visibility permits it on Android 14+.
 */
object SosLiveTrackingStartPolicy {
    enum class Decision {
        START_SERVICE,
        ALREADY_ACTIVE,
        DEFER_UNTIL_FOREGROUND,
        MISSING_PERMISSION,
        NO_ACTIVE_INCIDENT,
    }

    fun evaluateStart(
        activeIncident: SosIncident?,
        hasValidSession: Boolean,
        hasLocationPermission: Boolean,
        isForegroundPermitted: Boolean,
        currentlyTrackingIncidentId: String?,
    ): Decision {
        if (!hasValidSession || activeIncident == null || activeIncident.status != "active") {
            return Decision.NO_ACTIVE_INCIDENT
        }
        if (currentlyTrackingIncidentId == activeIncident.id) {
            return Decision.ALREADY_ACTIVE
        }
        if (!hasLocationPermission) {
            return Decision.MISSING_PERMISSION
        }
        if (!isForegroundPermitted) {
            return Decision.DEFER_UNTIL_FOREGROUND
        }
        return Decision.START_SERVICE
    }
}

/**
 * Pure JVM-testable engine driving [SosLiveLocationService]:
 * - Verifies active session, location permission, and backend incident ownership/status
 *   before enabling any location uploads.
 * - Enforces a minimum client upload interval (`10_000 ms`, well within the 12/60s backend limit).
 * - Keeps at most a single latest valid sample (never a stale-location queue burst).
 * - Applies bounded retry delays (15s, 30s, 60s) and stops cleanly on cancellation, remote
 *   closure, invalid session, or revoked permission without clearing SOS on transient failures.
 */
class SosLiveLocationEngine(
    private val gateway: LiveLocationGateway,
    private val scheduler: LiveTrackingScheduler,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    private val minUploadIntervalMs: Long = DEFAULT_MIN_UPLOAD_INTERVAL_MS,
    private val retryDelaysMs: LongArray = DEFAULT_RETRY_DELAYS_MS,
    private val maxConsecutiveTransientFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
) {
    private val lock = Any()
    private val stopped = AtomicBoolean(false)

    private var expectedIncidentId: String? = null
    private var verifiedIncidentId: String? = null
    private var verificationPending = false
    private var locationStreamStarted = false
    private var uploadInFlight = false

    private var pendingFix: LiveLocationTelemetry? = null
    private var lastUploadStartedAtMs: Long = 0L
    private var lastUploadedFixEpochMs: Long = 0L
    private var lastRejectedFixEpochMs: Long? = null
    private var consecutiveFailures = 0

    private var scheduledRetryTask: CancellableScheduledTask? = null
    private var scheduledThrottleTask: CancellableScheduledTask? = null
    private var scheduledWatchdogTask: CancellableScheduledTask? = null

    fun currentVerifiedIncidentId(): String? = synchronized(lock) { verifiedIncidentId }

    fun isRunning(): Boolean = !stopped.get()

    fun start(expectedIncidentId: String?) {
        val trimmedExpected = expectedIncidentId?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            if (stopped.get()) return
            if (verifiedIncidentId != null &&
                (trimmedExpected == null || verifiedIncidentId == trimmedExpected)
            ) {
                return
            }
            if (verificationPending && this.expectedIncidentId == trimmedExpected) {
                return
            }
            this.expectedIncidentId = trimmedExpected
            verificationPending = true
        }
        verifySessionAndIncident()
    }

    fun stop(reason: StopTrackingReason = StopTrackingReason.EXPLICIT_STOP) {
        val alreadyStopped = stopped.getAndSet(true)
        synchronized(lock) {
            scheduledRetryTask?.cancel()
            scheduledRetryTask = null
            scheduledThrottleTask?.cancel()
            scheduledThrottleTask = null
            scheduledWatchdogTask?.cancel()
            scheduledWatchdogTask = null
            pendingFix = null
            verificationPending = false
            verifiedIncidentId = null
            if (locationStreamStarted) {
                locationStreamStarted = false
            }
        }
        if (!alreadyStopped) {
            gateway.stopLocationUpdates()
            gateway.onStopRequested(reason)
        }
    }

    fun onLocationFix(rawFix: LiveLocationTelemetry) {
        if (stopped.get()) return
        if (!gateway.hasLocationPermission()) {
            stop(StopTrackingReason.PERMISSION_REVOKED)
            return
        }
        if (!gateway.hasValidSession()) {
            stop(StopTrackingReason.UNAUTHENTICATED)
            return
        }

        val nowMs = nowMsProvider()
        val candidate = LocationFixSample(
            latitude = rawFix.latitude,
            longitude = rawFix.longitude,
            accuracyMeters = rawFix.accuracyMeters,
            recordedAtEpochMs = rawFix.recordedAtEpochMs,
            isMock = rawFix.isMock,
        )
        if (!SosLocationClassifier.isValidFix(candidate, nowMs)) {
            return
        }

        synchronized(lock) {
            if (stopped.get() || verifiedIncidentId == null) return
            if (rawFix.recordedAtEpochMs <= lastUploadedFixEpochMs) return
            if (lastRejectedFixEpochMs == rawFix.recordedAtEpochMs) return
            val current = pendingFix
            if (current == null || isBetterOrNewerFix(current, rawFix, nowMs)) {
                pendingFix = rawFix
            }
        }
        tryFlushPendingSample()
    }

    fun onPermissionRevoked() {
        stop(StopTrackingReason.PERMISSION_REVOKED)
    }

    private fun verifySessionAndIncident() {
        if (stopped.get()) return
        if (!gateway.hasValidSession()) {
            stop(StopTrackingReason.UNAUTHENTICATED)
            return
        }
        if (!gateway.hasLocationPermission()) {
            stop(StopTrackingReason.PERMISSION_REVOKED)
            return
        }

        val enqueued = runCatching {
            scheduler.tryExecuteAsync {
                if (stopped.get()) return@tryExecuteAsync
                val userId = gateway.currentUserId()?.trim().orEmpty()
                if (!gateway.hasValidSession() || userId.isEmpty()) {
                    stop(StopTrackingReason.UNAUTHENTICATED)
                    return@tryExecuteAsync
                }

                when (val res = gateway.fetchVerifiedActiveIncident()) {
                    is ActiveIncidentFetchResult.Found -> {
                        val inc = res.incident
                        val expected = synchronized(lock) { expectedIncidentId }
                        if (inc.status != "active" || inc.citizenId != userId) {
                            stop(StopTrackingReason.INACTIVE_INCIDENT)
                            return@tryExecuteAsync
                        }
                        if (expected != null && inc.id != expected) {
                            stop(StopTrackingReason.INCIDENT_MISMATCH)
                            return@tryExecuteAsync
                        }

                        var shouldStartUpdates = false
                        synchronized(lock) {
                            if (stopped.get()) return@synchronized
                            verificationPending = false
                            verifiedIncidentId = inc.id
                            consecutiveFailures = 0
                            scheduledRetryTask = null
                            if (!locationStreamStarted) {
                                locationStreamStarted = true
                                shouldStartUpdates = true
                            }
                        }

                        if (shouldStartUpdates) {
                            val started = gateway.startLocationUpdates { fix -> onLocationFix(fix) }
                            val initialLastKnown = gateway.currentLastKnownFix()
                            if (!started && initialLastKnown == null) {
                                stop(StopTrackingReason.NO_PROVIDERS_OR_UNAVAILABLE)
                                return@tryExecuteAsync
                            }
                            if (initialLastKnown != null) {
                                onLocationFix(initialLastKnown)
                            }
                            scheduleWatchdog()
                        }
                    }
                    ActiveIncidentFetchResult.None -> {
                        stop(StopTrackingReason.INACTIVE_INCIDENT)
                    }
                    is ActiveIncidentFetchResult.Failed -> {
                        scheduleVerificationRetry()
                    }
                }
            }
        }.getOrDefault(false)

        if (!enqueued && !stopped.get()) {
            scheduleVerificationRetry()
        }
    }

    private fun scheduleVerificationRetry() {
        val delayMs: Long
        synchronized(lock) {
            if (stopped.get()) return
            consecutiveFailures += 1
            if (consecutiveFailures > maxConsecutiveTransientFailures) {
                stop(StopTrackingReason.RETRY_LIMIT_EXCEEDED)
                return
            }
            val idx = (consecutiveFailures - 1).coerceIn(0, retryDelaysMs.lastIndex)
            delayMs = retryDelaysMs[idx]
            scheduledRetryTask?.cancel()
            scheduledRetryTask = scheduler.scheduleDelayed(delayMs) {
                synchronized(lock) { scheduledRetryTask = null }
                if (!stopped.get()) {
                    verifySessionAndIncident()
                }
            }
        }
    }

    private fun tryFlushPendingSample() {
        val incidentId: String
        val sampleToSend: LiveLocationTelemetry
        val nowMs = nowMsProvider()

        synchronized(lock) {
            if (stopped.get()) return
            incidentId = verifiedIncidentId ?: return
            if (uploadInFlight) return
            if (scheduledRetryTask != null) return

            val candidate = pendingFix ?: return
            if (candidate.recordedAtEpochMs <= lastUploadedFixEpochMs) {
                pendingFix = null
                return
            }

            val elapsedSinceLastMs = if (lastUploadStartedAtMs == 0L) {
                minUploadIntervalMs
            } else {
                nowMs - lastUploadStartedAtMs
            }

            if (elapsedSinceLastMs < minUploadIntervalMs) {
                val remainingMs = (minUploadIntervalMs - elapsedSinceLastMs).coerceAtLeast(1L)
                scheduledThrottleTask?.cancel()
                scheduledThrottleTask = scheduler.scheduleDelayed(remainingMs) {
                    synchronized(lock) { scheduledThrottleTask = null }
                    tryFlushPendingSample()
                }
                return
            }

            pendingFix = null
            uploadInFlight = true
            lastUploadStartedAtMs = nowMs
            sampleToSend = candidate
        }

        val enqueued = runCatching {
            scheduler.tryExecuteAsync {
                if (stopped.get()) {
                    synchronized(lock) { uploadInFlight = false }
                    return@tryExecuteAsync
                }

                if (!gateway.hasLocationPermission()) {
                    synchronized(lock) { uploadInFlight = false }
                    stop(StopTrackingReason.PERMISSION_REVOKED)
                    return@tryExecuteAsync
                }

                if (!gateway.hasValidSession()) {
                    synchronized(lock) { uploadInFlight = false }
                    stop(StopTrackingReason.UNAUTHENTICATED)
                    return@tryExecuteAsync
                }

                val uploadRes = gateway.uploadLocation(
                    LocationUploadSample(
                        incidentId = incidentId,
                        latitude = sampleToSend.latitude,
                        longitude = sampleToSend.longitude,
                        accuracyMeters = sampleToSend.accuracyMeters,
                        recordedAtEpochMs = sampleToSend.recordedAtEpochMs,
                        isMock = sampleToSend.isMock,
                        speedMps = sampleToSend.speedMps,
                        headingDegrees = sampleToSend.headingDegrees,
                        batteryLevel = sampleToSend.batteryLevel,
                    ),
                )

                handleUploadOutcome(sampleToSend, uploadRes)
            }
        }.getOrDefault(false)

        if (!enqueued) {
            scheduleUploadRetry(sampleToSend)
        }
    }

    private fun handleUploadOutcome(
        sentSample: LiveLocationTelemetry,
        result: LocationUploadResult,
    ) {
        when (result) {
            is LocationUploadResult.Uploaded -> {
                val hasNewerPending: Boolean
                synchronized(lock) {
                    uploadInFlight = false
                    consecutiveFailures = 0
                    if (sentSample.recordedAtEpochMs > lastUploadedFixEpochMs) {
                        lastUploadedFixEpochMs = sentSample.recordedAtEpochMs
                    }
                    hasNewerPending = pendingFix != null
                }
                if (hasNewerPending && !stopped.get()) {
                    tryFlushPendingSample()
                }
            }
            is LocationUploadResult.InvalidSample -> {
                val hasNewerPending: Boolean
                synchronized(lock) {
                    uploadInFlight = false
                    hasNewerPending = pendingFix != null
                }
                if (hasNewerPending && !stopped.get()) {
                    tryFlushPendingSample()
                }
            }
            is LocationUploadResult.Rejected -> {
                // Drop this single backend-rejected sample without scheduling a retry or stopping tracking.
                val hasNewerPending: Boolean
                synchronized(lock) {
                    uploadInFlight = false
                    lastRejectedFixEpochMs = sentSample.recordedAtEpochMs
                    hasNewerPending = pendingFix != null
                }
                if (hasNewerPending && !stopped.get()) {
                    tryFlushPendingSample()
                }
            }
            is LocationUploadResult.Unauthenticated -> {
                synchronized(lock) { uploadInFlight = false }
                stop(StopTrackingReason.UNAUTHENTICATED)
            }
            is LocationUploadResult.InactiveIncident -> {
                synchronized(lock) { uploadInFlight = false }
                stop(StopTrackingReason.INACTIVE_INCIDENT)
            }
            is LocationUploadResult.Forbidden -> {
                // Re-check authoritative incident status before stopping or retrying.
                when (gateway.fetchVerifiedActiveIncident()) {
                    ActiveIncidentFetchResult.None -> {
                        synchronized(lock) { uploadInFlight = false }
                        stop(StopTrackingReason.INACTIVE_INCIDENT)
                    }
                    is ActiveIncidentFetchResult.Found -> scheduleUploadRetry(sentSample)
                    is ActiveIncidentFetchResult.Failed -> scheduleUploadRetry(sentSample)
                }
            }
            is LocationUploadResult.RateLimited,
            is LocationUploadResult.TransientError, -> {
                scheduleUploadRetry(sentSample)
            }
        }
    }

    private fun scheduleUploadRetry(failedSample: LiveLocationTelemetry) {
        synchronized(lock) {
            uploadInFlight = false
            if (stopped.get()) return
            consecutiveFailures += 1
            if (consecutiveFailures > maxConsecutiveTransientFailures) {
                stop(StopTrackingReason.RETRY_LIMIT_EXCEEDED)
                return
            }

            // Retain only the single newest valid fix (never accumulate a stale queue).
            val existingPending = pendingFix
            if (existingPending == null || failedSample.recordedAtEpochMs > existingPending.recordedAtEpochMs) {
                pendingFix = failedSample
            }

            val idx = (consecutiveFailures - 1).coerceIn(0, retryDelaysMs.lastIndex)
            val delayMs = retryDelaysMs[idx]
            scheduledRetryTask?.cancel()
            scheduledRetryTask = scheduler.scheduleDelayed(delayMs) {
                synchronized(lock) { scheduledRetryTask = null }
                if (!stopped.get()) {
                    tryFlushPendingSample()
                }
            }
        }
    }

    private fun isBetterOrNewerFix(
        current: LiveLocationTelemetry,
        candidate: LiveLocationTelemetry,
        nowMs: Long,
    ): Boolean {
        val currentAge = nowMs - current.recordedAtEpochMs
        val candidateAge = nowMs - candidate.recordedAtEpochMs
        val currentIsFresh = currentAge <= SosLocationClassifier.MAX_LIVE_GPS_AGE_MS
        val candidateIsFresh = candidateAge <= SosLocationClassifier.MAX_LIVE_GPS_AGE_MS
        if (candidateIsFresh && !currentIsFresh) return true
        if (!candidateIsFresh && currentIsFresh) return false

        // Within same freshness tier, prefer substantially newer fix; reject fixes >2s older
        // than pending; allow accuracy tie-breaking for simultaneous fixes (> lastUploaded).
        if (candidate.recordedAtEpochMs > current.recordedAtEpochMs + 2_000L) return true
        if (current.recordedAtEpochMs > candidate.recordedAtEpochMs + 2_000L) return false
        val curAcc = current.accuracyMeters ?: Double.MAX_VALUE
        val candAcc = candidate.accuracyMeters ?: Double.MAX_VALUE
        if (candAcc < curAcc) return true
        return candidate.recordedAtEpochMs > current.recordedAtEpochMs
    }

    private fun scheduleWatchdog() {
        synchronized(lock) {
            if (stopped.get() || !locationStreamStarted) return
            scheduledWatchdogTask?.cancel()
            scheduledWatchdogTask = scheduler.scheduleDelayed(WATCHDOG_INTERVAL_MS) {
                if (stopped.get()) return@scheduleDelayed
                if (!gateway.hasLocationPermission()) {
                    stop(StopTrackingReason.PERMISSION_REVOKED)
                    return@scheduleDelayed
                }
                if (!gateway.hasValidSession()) {
                    stop(StopTrackingReason.UNAUTHENTICATED)
                    return@scheduleDelayed
                }
                val latestFix = gateway.currentLastKnownFix()
                if (latestFix != null) {
                    onLocationFix(latestFix)
                } else {
                    tryFlushPendingSample()
                }
                scheduleWatchdog()
            }
        }
    }

    companion object {
        const val LOCATION_UPDATE_INTERVAL_MS = 12_000L
        const val DEFAULT_MIN_UPLOAD_INTERVAL_MS = 10_000L
        const val WATCHDOG_INTERVAL_MS = 15_000L
        val DEFAULT_RETRY_DELAYS_MS = longArrayOf(15_000L, 30_000L, 60_000L)
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 10
    }
}
