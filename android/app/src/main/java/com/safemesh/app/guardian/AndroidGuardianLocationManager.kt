package com.safemesh.app.guardian

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationCompat
import androidx.core.location.LocationManagerCompat
import com.safemesh.app.data.DeviceStateStore
import com.safemesh.app.data.SupabaseAuthRepository
import com.safemesh.app.data.newBoundedDaemonExecutor
import com.safemesh.app.location.CancellableScheduledTask
import com.safemesh.app.location.LocationFixSample
import com.safemesh.app.location.LocationListenerRegistry
import com.safemesh.app.location.SosLocationClassifier
import java.util.concurrent.RejectedExecutionException

/**
 * Manages Android [LocationManager] listeners and bounded upload scheduling for Guardian Mode.
 * Independent from active SOS foreground tracking so Guardian Mode never alters SOS streaming.
 */
class AndroidGuardianLocationController(
    context: Context,
    private val authRepository: SupabaseAuthRepository,
    private val stateStore: DeviceStateStore,
    private val guardianRepository: GuardianRepository,
    private val onUploadSuccess: (recordedAtIso: String, accuracyMeters: Double?) -> Unit,
    private val onTransientError: (String) -> Unit,
    private val onStopped: (GuardianSharingStopReason, String?) -> Unit,
) {
    private val appContext = context.applicationContext
    private val uploadExecutor = newBoundedDaemonExecutor(
        threadNamePrefix = "safemesh-guardian",
        workerCount = 1,
        queueCapacity = 6,
    )
    private val listenerRegistry = LocationListenerRegistry<LocationListener>()
    private var locationThread: HandlerThread? = null
    private var locationHandler: Handler? = null
    private var engine: GuardianLocationEngine? = null
    @Volatile
    private var lastEngine: GuardianLocationEngine? = null

    @Synchronized
    fun startSharing() {
        val current = engine
        if (current != null && current.isRunning()) {
            return
        }
        ensureHandlerThread()
        val created = GuardianLocationEngine(
            gateway = createGateway(),
            scheduler = createScheduler(),
        )
        engine = created
        lastEngine = created
        created.start()
    }

    @Synchronized
    fun stopSharing(
        reason: GuardianSharingStopReason = GuardianSharingStopReason.EXPLICIT_STOP,
        message: String? = null,
    ) {
        val current = engine
        engine = null
        if (current != null) {
            lastEngine = current
            current.stop(reason, message)
        }
        removeAllListenersOnly()
    }

    fun currentGeneration(): Long = (engine ?: lastEngine)?.currentGeneration() ?: 0L

    fun submitManualFix(expectedGeneration: Long, sample: GuardianLocationSample): Boolean {
        val current = synchronized(this) { engine } ?: return false
        return current.submitManualFix(expectedGeneration, sample)
    }

    /**
     * Waits (off the main thread) until any in-flight Guardian location HTTP request has
     * finished so subsequent `profiles` availability updates cannot be overtaken by a stale
     * in-flight `update-guardian-location` upsert.
     */
    fun awaitInFlightUploads(timeoutMs: Long = 8_000L): Boolean =
        (synchronized(this) { engine } ?: lastEngine)?.awaitNoUploadInFlight(timeoutMs) ?: true

    @Synchronized
    fun shutdown() {
        val current = engine
        engine = null
        if (current != null) {
            lastEngine = current
            current.stop(GuardianSharingStopReason.EXPLICIT_STOP, null)
        }
        val lm = runCatching { appContext.getSystemService(LocationManager::class.java) }.getOrNull()
        val removed = listenerRegistry.closeAndDrain()
        if (lm != null) {
            for (listener in removed) {
                runCatching { lm.removeUpdates(listener) }
            }
        }
        locationThread?.quitSafely()
        locationThread = null
        locationHandler = null
        uploadExecutor.shutdown()
    }

    fun isSharingRunning(): Boolean = engine?.isRunning() == true

    private fun ensureHandlerThread() {
        if (locationThread == null) {
            locationThread = HandlerThread("safemesh-guardian-loc").apply { start() }
            locationHandler = Handler(locationThread!!.looper)
        }
    }

    private fun createGateway(): GuardianLocationGateway = object : GuardianLocationGateway {
        override fun hasValidSession(): Boolean =
            !authRepository.getFreshAccessToken().isNullOrBlank() &&
                !stateStore.getAuthSession()?.userId.isNullOrBlank()

        override fun hasLocationPermission(): Boolean {
            val fine = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            return fine || coarse
        }

        override fun isLocationEnabled(): Boolean {
            val lm = appContext.getSystemService(LocationManager::class.java) ?: return false
            return LocationManagerCompat.isLocationEnabled(lm)
        }

        @SuppressLint("MissingPermission")
        override fun currentFreshLastKnownFix(): GuardianLocationSample? {
            if (!hasLocationPermission()) return null
            val lm = appContext.getSystemService(LocationManager::class.java) ?: return null
            val providers = listOfNotNull(
                LocationManager.GPS_PROVIDER,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) LocationManager.FUSED_PROVIDER else null,
                LocationManager.NETWORK_PROVIDER,
            )
            val nowMs = System.currentTimeMillis()
            var newest: GuardianLocationSample? = null
            for (provider in providers) {
                val loc = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
                val sample = loc.toGuardianSample()
                val fix = LocationFixSample(
                    latitude = sample.latitude,
                    longitude = sample.longitude,
                    accuracyMeters = sample.accuracyMeters,
                    recordedAtEpochMs = sample.recordedAtEpochMs,
                    isMock = sample.isMock,
                )
                if (SosLocationClassifier.isValidFix(fix, nowMs) &&
                    nowMs - sample.recordedAtEpochMs <= GuardianRepository.MAX_GUARDIAN_FIX_AGE_MS &&
                    (newest == null || sample.recordedAtEpochMs > newest.recordedAtEpochMs)
                ) {
                    newest = sample
                }
            }
            return newest
        }

        override fun uploadDiscoveryLocation(sample: GuardianLocationSample): GuardianLocationUploadResult =
            guardianRepository.updateGuardianDiscoveryLocation(sample)

        @SuppressLint("MissingPermission")
        override fun startLocationUpdates(onFix: (GuardianLocationSample) -> Unit): Boolean {
            removeAllListenersOnly()
            if (listenerRegistry.isClosed()) return false

            val fine = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            if (!fine && !coarse) return false

            val lm = appContext.getSystemService(LocationManager::class.java) ?: return false
            val looper = locationThread?.looper ?: return false

            // Prefer low-power Fused/Network alongside GPS at a 60s interval to avoid unnecessary battery drain.
            val providers = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)
                ) {
                    add(LocationManager.FUSED_PROVIDER)
                }
                if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
                    add(LocationManager.NETWORK_PROVIDER)
                }
                if (fine && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
                    add(LocationManager.GPS_PROVIDER)
                }
            }
            if (providers.isEmpty()) return false

            var registeredAny = false
            for (provider in providers) {
                if (listenerRegistry.isClosed()) break
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        onFix(location.toGuardianSample())
                    }

                    @Deprecated("Deprecated in Android SDK")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                    override fun onProviderEnabled(provider: String) = Unit
                    override fun onProviderDisabled(provider: String) = Unit
                }
                val requested = runCatching {
                    lm.requestLocationUpdates(
                        provider,
                        GuardianLocationEngine.DEFAULT_MIN_UPDATE_INTERVAL_MS,
                        0f,
                        listener,
                        looper,
                    )
                    true
                }.getOrDefault(false)

                if (requested) {
                    if (listenerRegistry.addIfOpen(listener)) {
                        registeredAny = true
                    } else {
                        runCatching { lm.removeUpdates(listener) }
                    }
                }
            }
            return registeredAny
        }

        override fun stopLocationUpdates() {
            removeAllListenersOnly()
        }

        override fun onUploadSucceeded(recordedAtIso: String, accuracyMeters: Double?) {
            onUploadSuccess(recordedAtIso, accuracyMeters)
        }

        override fun onUploadTransientError(message: String) {
            onTransientError(message)
        }

        override fun onSharingStopped(reason: GuardianSharingStopReason, message: String?) {
            onStopped(reason, message)
        }
    }

    private fun createScheduler(): GuardianScheduler = object : GuardianScheduler {
        override fun tryExecuteAsync(task: () -> Unit): Boolean {
            if (uploadExecutor.isShutdown) return false
            return try {
                uploadExecutor.execute(task)
                true
            } catch (_: RejectedExecutionException) {
                Log.w(TAG, "Guardian upload queue full or shut down")
                false
            }
        }

        override fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask {
            val handler = locationHandler ?: return object : CancellableScheduledTask {
                override fun cancel() = Unit
            }
            val runnable = Runnable { task() }
            handler.postDelayed(runnable, delayMs.coerceAtLeast(1L))
            return object : CancellableScheduledTask {
                override fun cancel() {
                    handler.removeCallbacks(runnable)
                }
            }
        }
    }

    private fun removeAllListenersOnly() {
        val lm = runCatching { appContext.getSystemService(LocationManager::class.java) }.getOrNull()
        val removed = listenerRegistry.drainActive()
        if (lm != null) {
            for (listener in removed) {
                runCatching { lm.removeUpdates(listener) }
            }
        }
    }

    private fun Location.toGuardianSample(): GuardianLocationSample =
        GuardianLocationSample(
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = if (hasAccuracy()) accuracy.toDouble() else null,
            recordedAtEpochMs = time,
            isMock = LocationCompat.isMock(this),
        )

    private companion object {
        const val TAG = "GuardianLocController"
    }
}
