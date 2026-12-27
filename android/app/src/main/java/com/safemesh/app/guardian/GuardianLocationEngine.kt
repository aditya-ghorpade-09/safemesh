package com.safemesh.app.guardian

import com.safemesh.app.location.CancellableScheduledTask
import com.safemesh.app.location.LocationFixSample
import com.safemesh.app.location.SosLocationClassifier
import java.util.concurrent.atomic.AtomicBoolean

interface GuardianLocationGateway {
    fun hasValidSession(): Boolean
    fun hasLocationPermission(): Boolean
    fun isLocationEnabled(): Boolean
    fun currentFreshLastKnownFix(): GuardianLocationSample?
    fun uploadDiscoveryLocation(sample: GuardianLocationSample): GuardianLocationUploadResult
    fun startLocationUpdates(onFix: (GuardianLocationSample) -> Unit): Boolean
    fun stopLocationUpdates()
    fun onUploadSucceeded(recordedAtIso: String, accuracyMeters: Double?)
    fun onUploadTransientError(message: String)
    fun onSharingStopped(reason: GuardianSharingStopReason, message: String?)
}

interface GuardianScheduler {
    fun tryExecuteAsync(task: () -> Unit): Boolean
    fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask
}

/**
 * Pure JVM-testable engine driving low-battery Guardian discovery location updates:
 * - Enforces a minimum 60s interval between normal uploads (well within the 300s backend window).
 * - Deduplicates stationary coordinates (< 15m moved) for up to 120s before sending a freshness heartbeat.
 * - Rejects duplicate fix timestamps, mock fixes, stale fixes, or invalid coordinates.
 * - Stops cleanly on explicit stop, sign-out, permission loss, GPS disabled, or 401/403 from backend.
 */
class GuardianLocationEngine(
    private val gateway: GuardianLocationGateway,
    private val scheduler: GuardianScheduler,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    private val minUpdateIntervalMs: Long = DEFAULT_MIN_UPDATE_INTERVAL_MS,
    private val stationaryHeartbeatMs: Long = DEFAULT_STATIONARY_HEARTBEAT_MS,
    private val minMovementMeters: Double = DEFAULT_MIN_MOVEMENT_METERS,
    private val retryDelaysMs: LongArray = DEFAULT_RETRY_DELAYS_MS,
) {
    private val lock = Object()
    private val running = AtomicBoolean(false)

    private var sessionGeneration: Long = 0L
    private var uploadInFlight = false
    private var pendingFix: GuardianLocationSample? = null
    private var lastUploadedSample: GuardianLocationSample? = null
    private var lastUploadAtMs: Long = 0L
    private var consecutiveFailures = 0

    private var scheduledThrottleTask: CancellableScheduledTask? = null
    private var scheduledRetryTask: CancellableScheduledTask? = null

    fun isRunning(): Boolean = running.get()

    fun currentGeneration(): Long = synchronized(lock) { sessionGeneration }

    fun awaitNoUploadInFlight(timeoutMs: Long = 8_000L): Boolean {
        val deadlineMs = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        synchronized(lock) {
            while (uploadInFlight) {
                val remaining = deadlineMs - System.currentTimeMillis()
                if (remaining <= 0L) {
                    return false
                }
                lock.wait(remaining)
            }
            return true
        }
    }

    fun start() {
        if (!gateway.hasValidSession()) {
            gateway.onSharingStopped(GuardianSharingStopReason.UNAUTHENTICATED, "Sign in required for Guardian Mode.")
            return
        }
        if (!gateway.hasLocationPermission()) {
            gateway.onSharingStopped(
                GuardianSharingStopReason.PERMISSION_REVOKED,
                "Location permission is required to share Guardian availability.",
            )
            return
        }
        if (!gateway.isLocationEnabled()) {
            gateway.onSharingStopped(
                GuardianSharingStopReason.GPS_DISABLED,
                "Device location / GPS is turned off.",
            )
            return
        }
        if (!running.compareAndSet(false, true)) {
            return
        }
        synchronized(lock) {
            sessionGeneration += 1L
        }

        val started = gateway.startLocationUpdates { fix -> onLocationFix(fix) }
        val initialFix = gateway.currentFreshLastKnownFix()
        if (!started && initialFix == null) {
            stop(GuardianSharingStopReason.NO_PROVIDERS, "No location provider is enabled on this device.")
            return
        }

        if (initialFix != null) {
            onLocationFix(initialFix)
        }
    }

    fun stop(
        reason: GuardianSharingStopReason = GuardianSharingStopReason.EXPLICIT_STOP,
        message: String? = null,
    ) {
        val wasRunning = running.getAndSet(false)
        synchronized(lock) {
            sessionGeneration += 1L
            scheduledThrottleTask?.cancel()
            scheduledThrottleTask = null
            scheduledRetryTask?.cancel()
            scheduledRetryTask = null
            pendingFix = null
            consecutiveFailures = 0
        }
        gateway.stopLocationUpdates()
        if (wasRunning) {
            gateway.onSharingStopped(reason, message)
        }
    }

    /**
     * Submits an explicitly requested manual fix only if sharing is still running in [expectedGeneration].
     * Bypasses stationary/60s throttling without bypassing validity/duplicate/upload-in-flight guards.
     */
    fun submitManualFix(expectedGeneration: Long, fix: GuardianLocationSample): Boolean {
        if (!running.get()) return false
        if (!gateway.hasValidSession()) {
            stop(GuardianSharingStopReason.UNAUTHENTICATED, "Session ended; stopped Guardian location sharing.")
            return false
        }
        if (!gateway.hasLocationPermission()) {
            stop(GuardianSharingStopReason.PERMISSION_REVOKED, "Location permission revoked.")
            return false
        }
        if (!gateway.isLocationEnabled()) {
            stop(GuardianSharingStopReason.GPS_DISABLED, "Device location / GPS turned off.")
            return false
        }
        val nowMs = nowMsProvider()
        val sample = LocationFixSample(
            latitude = fix.latitude,
            longitude = fix.longitude,
            accuracyMeters = fix.accuracyMeters,
            recordedAtEpochMs = fix.recordedAtEpochMs,
            isMock = fix.isMock,
        )
        if (!SosLocationClassifier.isValidFix(sample, nowMs)) return false
        if (nowMs - fix.recordedAtEpochMs > GuardianRepository.MAX_GUARDIAN_FIX_AGE_MS) return false

        val capturedGen: Long
        synchronized(lock) {
            if (!running.get() || sessionGeneration != expectedGeneration) return false
            if (uploadInFlight) return false
            capturedGen = sessionGeneration
            uploadInFlight = true
        }
        return enqueueUploadLockedResult(fix, capturedGen, fromManualRefresh = true)
    }

    fun onLocationFix(fix: GuardianLocationSample) {
        if (!running.get()) return
        if (!gateway.hasValidSession()) {
            stop(GuardianSharingStopReason.UNAUTHENTICATED, "Session ended; stopped Guardian location sharing.")
            return
        }
        if (!gateway.hasLocationPermission()) {
            stop(GuardianSharingStopReason.PERMISSION_REVOKED, "Location permission revoked.")
            return
        }
        if (!gateway.isLocationEnabled()) {
            stop(GuardianSharingStopReason.GPS_DISABLED, "Device location / GPS turned off.")
            return
        }

        val nowMs = nowMsProvider()
        val sample = LocationFixSample(
            latitude = fix.latitude,
            longitude = fix.longitude,
            accuracyMeters = fix.accuracyMeters,
            recordedAtEpochMs = fix.recordedAtEpochMs,
            isMock = fix.isMock,
        )
        if (!SosLocationClassifier.isValidFix(sample, nowMs)) return
        if (nowMs - fix.recordedAtEpochMs > GuardianRepository.MAX_GUARDIAN_FIX_AGE_MS) return

        synchronized(lock) {
            if (!running.get()) return
            val lastSample = lastUploadedSample
            if (lastSample != null && fix.recordedAtEpochMs <= lastSample.recordedAtEpochMs) {
                return
            }
            val currentPending = pendingFix
            if (currentPending == null || fix.recordedAtEpochMs > currentPending.recordedAtEpochMs) {
                pendingFix = fix
            }
        }
        tryFlushPendingFix()
    }

    private fun tryFlushPendingFix() {
        val candidate: GuardianLocationSample
        val capturedGen: Long
        val nowMs = nowMsProvider()

        synchronized(lock) {
            if (!running.get()) return
            if (uploadInFlight) return
            if (scheduledRetryTask != null) return

            val pending = pendingFix ?: return
            val lastSample = lastUploadedSample
            if (lastSample != null && pending.recordedAtEpochMs <= lastSample.recordedAtEpochMs) {
                pendingFix = null
                return
            }

            if (lastSample != null && lastUploadAtMs > 0L) {
                val elapsedMs = (nowMs - lastUploadAtMs).coerceAtLeast(0L)
                val movedMeters = GuardianGeoMath.distanceMeters(
                    lastSample.latitude,
                    lastSample.longitude,
                    pending.latitude,
                    pending.longitude,
                )
                val requiredWaitMs = if (movedMeters < minMovementMeters) {
                    stationaryHeartbeatMs
                } else {
                    minUpdateIntervalMs
                }
                if (elapsedMs < requiredWaitMs) {
                    val remainingMs = (requiredWaitMs - elapsedMs).coerceAtLeast(1L)
                    val waitGen = sessionGeneration
                    scheduledThrottleTask?.cancel()
                    scheduledThrottleTask = scheduler.scheduleDelayed(remainingMs) {
                        synchronized(lock) {
                            scheduledThrottleTask = null
                            if (!running.get() || sessionGeneration != waitGen) return@scheduleDelayed
                        }
                        tryFlushPendingFix()
                    }
                    return
                }
            }

            pendingFix = null
            uploadInFlight = true
            capturedGen = sessionGeneration
            candidate = pending
        }

        enqueueUploadLockedResult(candidate, capturedGen, fromManualRefresh = false)
    }

    private fun enqueueUploadLockedResult(
        candidate: GuardianLocationSample,
        capturedGen: Long,
        fromManualRefresh: Boolean,
    ): Boolean {
        val enqueued = runCatching {
            scheduler.tryExecuteAsync {
                val stillActive = running.get() && synchronized(lock) { sessionGeneration == capturedGen }
                if (!stillActive) {
                    synchronized(lock) {
                        uploadInFlight = false
                        lock.notifyAll()
                    }
                    return@tryExecuteAsync
                }

                val result = try {
                    gateway.uploadDiscoveryLocation(candidate)
                } catch (t: Throwable) {
                    GuardianLocationUploadResult.TransientError(
                        t.message ?: "Unable to upload Guardian location.",
                    )
                }
                handleUploadResult(candidate, result, capturedGen)
            }
        }.getOrDefault(false)

        if (!enqueued) {
            if (fromManualRefresh) {
                synchronized(lock) {
                    uploadInFlight = false
                    lock.notifyAll()
                }
            } else {
                scheduleTransientRetry(candidate, "Guardian update queue busy; retrying shortly.", capturedGen)
            }
        }
        return enqueued
    }

    private fun handleUploadResult(
        sentSample: GuardianLocationSample,
        result: GuardianLocationUploadResult,
        capturedGen: Long,
    ) {
        val staleAfterStop: Boolean
        synchronized(lock) {
            uploadInFlight = false
            lock.notifyAll()
            staleAfterStop = !running.get() || sessionGeneration != capturedGen
        }
        if (staleAfterStop) {
            return
        }

        when (result) {
            is GuardianLocationUploadResult.Uploaded -> {
                val hasNewerPending: Boolean
                synchronized(lock) {
                    if (!running.get() || sessionGeneration != capturedGen) return
                    consecutiveFailures = 0
                    lastUploadedSample = sentSample
                    lastUploadAtMs = nowMsProvider()
                    hasNewerPending = pendingFix != null
                }
                gateway.onUploadSucceeded(result.recordedAtIso, sentSample.accuracyMeters)
                if (hasNewerPending && running.get()) {
                    tryFlushPendingFix()
                }
            }
            is GuardianLocationUploadResult.InvalidSample,
            is GuardianLocationUploadResult.Rejected, -> {
                val hasNewerPending: Boolean
                synchronized(lock) {
                    if (!running.get() || sessionGeneration != capturedGen) return
                    hasNewerPending = pendingFix != null
                }
                if (hasNewerPending && running.get()) {
                    tryFlushPendingFix()
                }
            }
            is GuardianLocationUploadResult.TransientError -> {
                scheduleTransientRetry(sentSample, result.message, capturedGen)
            }
            is GuardianLocationUploadResult.Unauthenticated -> {
                stop(GuardianSharingStopReason.UNAUTHENTICATED, result.message)
            }
            is GuardianLocationUploadResult.NotAvailable -> {
                stop(GuardianSharingStopReason.NOT_AVAILABLE_ON_SERVER, result.message)
            }
        }
    }

    private fun scheduleTransientRetry(
        failedSample: GuardianLocationSample,
        message: String,
        capturedGen: Long,
    ) {
        var stoppedBeforeSchedule = false
        synchronized(lock) {
            uploadInFlight = false
            lock.notifyAll()
            if (!running.get() || sessionGeneration != capturedGen) {
                stoppedBeforeSchedule = true
            } else {
                consecutiveFailures += 1
                val existingPending = pendingFix
                if (existingPending == null || failedSample.recordedAtEpochMs > existingPending.recordedAtEpochMs) {
                    pendingFix = failedSample
                }
                val idx = (consecutiveFailures - 1).coerceIn(0, retryDelaysMs.lastIndex)
                val delayMs = retryDelaysMs[idx]
                scheduledRetryTask?.cancel()
                scheduledRetryTask = scheduler.scheduleDelayed(delayMs) {
                    synchronized(lock) {
                        scheduledRetryTask = null
                        if (!running.get() || sessionGeneration != capturedGen) return@scheduleDelayed
                    }
                    tryFlushPendingFix()
                }
            }
        }
        if (!stoppedBeforeSchedule) {
            gateway.onUploadTransientError(message)
        }
    }

    companion object {
        const val DEFAULT_MIN_UPDATE_INTERVAL_MS = 60_000L
        const val DEFAULT_STATIONARY_HEARTBEAT_MS = 120_000L
        const val DEFAULT_MIN_MOVEMENT_METERS = 15.0
        val DEFAULT_RETRY_DELAYS_MS = longArrayOf(15_000L, 30_000L, 60_000L)
    }
}
