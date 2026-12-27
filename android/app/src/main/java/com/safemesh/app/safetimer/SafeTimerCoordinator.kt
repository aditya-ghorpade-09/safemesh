package com.safemesh.app.safetimer

import android.content.Context
import com.safemesh.app.BuildConfig
import com.safemesh.app.data.AuthResult
import com.safemesh.app.data.PersistedSafeTimerState
import com.safemesh.app.data.SafeTimer
import com.safemesh.app.data.SafeTimerClock
import com.safemesh.app.data.SafeTimerErrorCode
import com.safemesh.app.data.SafeTimerIncidentConflict
import com.safemesh.app.data.SafeTimerPendingAction
import com.safemesh.app.data.SafeTimerReconcileResult
import com.safemesh.app.data.SafeTimerRepository
import com.safemesh.app.data.SafeTimerResponse
import com.safemesh.app.data.SafeTimerResult
import com.safemesh.app.data.SafeTimerStateStore
import com.safemesh.app.data.SafeTimerStatus
import com.safemesh.app.data.SafetyPinRepository
import com.safemesh.app.data.SharedPrefsDeviceStateStore
import com.safemesh.app.data.SharedPrefsSafeTimerStateStore
import com.safemesh.app.data.SosIncident
import com.safemesh.app.data.SupabaseAuthRepository
import com.safemesh.app.fcm.SafeMeshNotificationManager

interface SafeTimerNotifier {
    fun showActiveTimer(timerId: String, deadlineLocalWallMs: Long?, exactScheduleMissing: Boolean)
    fun showExpiryPendingTimer(timerId: String, windowDeadlineLocalWallMs: Long?, exactScheduleMissing: Boolean)
    fun showTriggeredSosOutcome(timerId: String, incidentId: String)
    fun showConflictOutcome(timerId: String, conflict: SafeTimerIncidentConflict)
    fun dismissTimerNotification()
}

interface ReconcileWorkScheduler {
    fun enqueueDeferredReconcile()
    fun cancelDeferredReconcile()
}

enum class SessionCheckStatus {
    AUTHENTICATED,
    UNAUTHENTICATED,
    TRANSIENT_FAILURE,
}

fun interface SafeTimerSessionChecker {
    fun ensureAuthenticatedSession(): SessionCheckStatus
}

sealed class CoordinatorOutcome {
    data class ActiveScheduled(
        val timer: SafeTimer,
        val scheduleResult: AlarmScheduleResult,
    ) : CoordinatorOutcome()

    data class EnteredExpiryPending(
        val timer: SafeTimer,
        val scheduleResult: AlarmScheduleResult,
    ) : CoordinatorOutcome()

    data class TriggeredSos(
        val timer: SafeTimer?,
        val incident: SosIncident,
        val duplicatePrevented: Boolean,
    ) : CoordinatorOutcome()

    data class ConflictRecorded(
        val timer: SafeTimer?,
        val conflict: SafeTimerIncidentConflict,
    ) : CoordinatorOutcome()

    data class ResolvedClosed(val timerId: String?) : CoordinatorOutcome()
    data class IgnoredStaleAlarm(val alarmTimerId: String) : CoordinatorOutcome()
    data class DeferredForRetry(val reason: String) : CoordinatorOutcome()
    data class DeferredUnauthenticated(val reason: String) : CoordinatorOutcome()
    data object NoOpenTimer : CoordinatorOutcome()
}

class AndroidSafeTimerNotifier(
    context: Context,
) : SafeTimerNotifier {
    private val appContext = context.applicationContext

    override fun showActiveTimer(
        timerId: String,
        deadlineLocalWallMs: Long?,
        exactScheduleMissing: Boolean,
    ) {
        SafeMeshNotificationManager.showActiveSafeTimerNotification(
            context = appContext,
            timerId = timerId,
            deadlineLocalWallMs = deadlineLocalWallMs,
            exactScheduleMissing = exactScheduleMissing,
        )
    }

    override fun showExpiryPendingTimer(
        timerId: String,
        windowDeadlineLocalWallMs: Long?,
        exactScheduleMissing: Boolean,
    ) {
        SafeMeshNotificationManager.showExpiryPendingSafeTimerNotification(
            context = appContext,
            timerId = timerId,
            windowDeadlineLocalWallMs = windowDeadlineLocalWallMs,
            exactScheduleMissing = exactScheduleMissing,
        )
    }

    override fun showTriggeredSosOutcome(timerId: String, incidentId: String) {
        SafeMeshNotificationManager.showSafeTimerOutcomeNotification(
            context = appContext,
            timerId = timerId,
            title = "Safe Timer Triggered SOS",
            body = "Your Safe Timer was not cancelled in time and triggered an active SOS alert.",
            incidentId = incidentId,
        )
    }

    override fun showConflictOutcome(timerId: String, conflict: SafeTimerIncidentConflict) {
        val body = if (conflict.activeIncidentConflict) {
            "Safe Timer expired while an existing SOS incident was already active; no duplicate SOS was created."
        } else {
            "Safe Timer closed with an earlier SOS conflict record; no new SOS was created."
        }
        SafeMeshNotificationManager.showSafeTimerOutcomeNotification(
            context = appContext,
            timerId = timerId,
            title = "Safe Timer Closed (Existing SOS)",
            body = body,
            incidentId = if (conflict.activeIncidentConflict) conflict.conflictingIncidentId else null,
        )
    }

    override fun dismissTimerNotification() {
        SafeMeshNotificationManager.dismissSafeTimerNotification(appContext)
    }
}

/**
 * Authoritative local/server coordinator for Safe Timer alarms, silent notifications,
 * reboot/offline reconciliation, and stale-alarm filtering.
 */
class SafeTimerCoordinator(
    private val repository: SafeTimerRepository,
    private val stateStore: SafeTimerStateStore,
    private val alarmGateway: SafeTimerAlarmGateway,
    private val notifier: SafeTimerNotifier,
    private val workScheduler: ReconcileWorkScheduler,
    private val sessionChecker: SafeTimerSessionChecker,
    private val wallNowProvider: () -> Long = { System.currentTimeMillis() },
) {
    /**
     * Synchronizes alarms, local store, and notifications right after an interactive
     * `start`, `extend`, `cancel`, or `trigger` response.
     */
    fun syncFromActionResponse(
        response: SafeTimerResponse,
        previousTimerId: String? = null,
    ): CoordinatorOutcome {
        val timer = response.timer
        val offsetMs = response.serverClockOffsetMs ?: stateStore.getTimerState()?.serverClockOffsetMs ?: 0L
        if (!previousTimerId.isNullOrBlank() && previousTimerId != timer?.id) {
            alarmGateway.cancelAllForTimer(previousTimerId)
        }
        if (timer == null) {
            return CoordinatorOutcome.NoOpenTimer
        }

        return when (timer.status) {
            SafeTimerStatus.ACTIVE -> scheduleActiveTimer(timer, offsetMs)
            SafeTimerStatus.EXPIRY_PENDING -> scheduleExpiryPendingTimer(timer, offsetMs)
            SafeTimerStatus.CANCELLED -> {
                alarmGateway.cancelAllForTimer(timer.id)
                workScheduler.cancelDeferredReconcile()
                notifier.dismissTimerNotification()
                CoordinatorOutcome.ResolvedClosed(timer.id)
            }
            SafeTimerStatus.TRIGGERED -> {
                alarmGateway.cancelAllForTimer(timer.id)
                workScheduler.cancelDeferredReconcile()
                handleTriggeredOutcome(
                    timer = timer,
                    incident = response.incident,
                    conflict = response.conflict,
                )
            }
        }
    }

    fun handleFirstDeadlineAlarm(alarmTimerId: String): CoordinatorOutcome {
        val trimmedId = alarmTimerId.trim()
        val saved = stateStore.getTimerState()
        if (trimmedId.isEmpty() || saved == null || saved.timerId != trimmedId) {
            if (trimmedId.isNotEmpty()) alarmGateway.cancelAllForTimer(trimmedId)
            return CoordinatorOutcome.IgnoredStaleAlarm(trimmedId)
        }
        if (!saved.status.isOpen) {
            alarmGateway.cancelAllForTimer(trimmedId)
            notifier.dismissTimerNotification()
            return CoordinatorOutcome.ResolvedClosed(trimmedId)
        }

        stateStore.updatePendingAction(SafeTimerPendingAction.ENTER_EXPIRY_PENDING)

        when (sessionChecker.ensureAuthenticatedSession()) {
            SessionCheckStatus.AUTHENTICATED -> Unit
            SessionCheckStatus.UNAUTHENTICATED -> {
                workScheduler.cancelDeferredReconcile()
                return CoordinatorOutcome.DeferredUnauthenticated("Session unavailable for expiry transition.")
            }
            SessionCheckStatus.TRANSIENT_FAILURE -> {
                workScheduler.enqueueDeferredReconcile()
                return CoordinatorOutcome.DeferredForRetry("Offline or transient auth failure.")
            }
        }

        val recRes = repository.reconcile()
        if (recRes is SafeTimerResult.Failure) {
            stateStore.updatePendingAction(SafeTimerPendingAction.ENTER_EXPIRY_PENDING)
            if (recRes.error.code == SafeTimerErrorCode.UNAUTHENTICATED) {
                workScheduler.cancelDeferredReconcile()
                return CoordinatorOutcome.DeferredUnauthenticated(recRes.error.message)
            }
            workScheduler.enqueueDeferredReconcile()
            return CoordinatorOutcome.DeferredForRetry(recRes.error.message)
        }

        val rec = (recRes as SafeTimerResult.Success).value
        return processReconcileState(rec, trackedTimerId = trimmedId, preferEnterPending = true)
    }

    fun handleSecondDeadlineAlarm(alarmTimerId: String): CoordinatorOutcome {
        val trimmedId = alarmTimerId.trim()
        val saved = stateStore.getTimerState()
        if (trimmedId.isEmpty() || saved == null || saved.timerId != trimmedId) {
            if (trimmedId.isNotEmpty()) alarmGateway.cancelAllForTimer(trimmedId)
            return CoordinatorOutcome.IgnoredStaleAlarm(trimmedId)
        }
        if (!saved.status.isOpen) {
            alarmGateway.cancelAllForTimer(trimmedId)
            notifier.dismissTimerNotification()
            return CoordinatorOutcome.ResolvedClosed(trimmedId)
        }

        stateStore.updatePendingAction(SafeTimerPendingAction.TRIGGER)

        when (sessionChecker.ensureAuthenticatedSession()) {
            SessionCheckStatus.AUTHENTICATED -> Unit
            SessionCheckStatus.UNAUTHENTICATED -> {
                workScheduler.cancelDeferredReconcile()
                return CoordinatorOutcome.DeferredUnauthenticated("Session unavailable for trigger check.")
            }
            SessionCheckStatus.TRANSIENT_FAILURE -> {
                workScheduler.enqueueDeferredReconcile()
                return CoordinatorOutcome.DeferredForRetry("Offline or transient auth failure.")
            }
        }

        val recRes = repository.reconcile()
        if (recRes is SafeTimerResult.Failure) {
            stateStore.updatePendingAction(SafeTimerPendingAction.TRIGGER)
            if (recRes.error.code == SafeTimerErrorCode.UNAUTHENTICATED) {
                workScheduler.cancelDeferredReconcile()
                return CoordinatorOutcome.DeferredUnauthenticated(recRes.error.message)
            }
            workScheduler.enqueueDeferredReconcile()
            return CoordinatorOutcome.DeferredForRetry(recRes.error.message)
        }

        val rec = (recRes as SafeTimerResult.Success).value
        return processReconcileState(rec, trackedTimerId = trimmedId, preferEnterPending = false)
    }

    fun handleSystemRecovery(): CoordinatorOutcome {
        val saved = stateStore.getTimerState() ?: return CoordinatorOutcome.NoOpenTimer
        if (!saved.status.isOpen) {
            alarmGateway.cancelAllForTimer(saved.timerId)
            stateStore.clearTimerState()
            notifier.dismissTimerNotification()
            return CoordinatorOutcome.ResolvedClosed(saved.timerId)
        }

        stateStore.updatePendingAction(saved.pendingAction ?: SafeTimerPendingAction.RECONCILE)

        when (sessionChecker.ensureAuthenticatedSession()) {
            SessionCheckStatus.AUTHENTICATED -> Unit
            SessionCheckStatus.UNAUTHENTICATED -> {
                // Preserve local metadata until user signs back in; do not spin WorkManager while logged out.
                workScheduler.cancelDeferredReconcile()
                return CoordinatorOutcome.DeferredUnauthenticated("Session unavailable; preserving timer state.")
            }
            SessionCheckStatus.TRANSIENT_FAILURE -> {
                workScheduler.enqueueDeferredReconcile()
                return CoordinatorOutcome.DeferredForRetry("Offline during recovery; scheduled deferred reconcile.")
            }
        }

        val recRes = repository.reconcile()
        if (recRes is SafeTimerResult.Failure) {
            stateStore.updatePendingAction(saved.pendingAction ?: SafeTimerPendingAction.RECONCILE)
            if (recRes.error.code == SafeTimerErrorCode.UNAUTHENTICATED) {
                workScheduler.cancelDeferredReconcile()
                return CoordinatorOutcome.DeferredUnauthenticated(recRes.error.message)
            }
            workScheduler.enqueueDeferredReconcile()
            return CoordinatorOutcome.DeferredForRetry(recRes.error.message)
        }

        val rec = (recRes as SafeTimerResult.Success).value
        return processReconcileState(rec, trackedTimerId = saved.timerId, preferEnterPending = false)
    }

    fun applyReconcileResult(
        rec: SafeTimerReconcileResult,
        trackedTimerId: String?,
        preferEnterPending: Boolean = false,
    ): CoordinatorOutcome = processReconcileState(
        rec = rec,
        trackedTimerId = trackedTimerId,
        preferEnterPending = preferEnterPending,
    )

    private fun processReconcileState(
        rec: SafeTimerReconcileResult,
        trackedTimerId: String?,
        preferEnterPending: Boolean,
    ): CoordinatorOutcome {
        val openTimer = rec.openTimer
        val serverNowMs = SafeTimerClock.parseIsoEpochMs(rec.serverNow)

        if (openTimer == null) {
            if (!trackedTimerId.isNullOrBlank()) {
                alarmGateway.cancelAllForTimer(trackedTimerId)
            }
            val latest = rec.latestTimer
            if (latest != null && !latest.id.isBlank()) {
                alarmGateway.cancelAllForTimer(latest.id)
            }
            workScheduler.cancelDeferredReconcile()
            if (latest != null &&
                !trackedTimerId.isNullOrBlank() &&
                latest.id == trackedTimerId &&
                latest.status == SafeTimerStatus.TRIGGERED
            ) {
                val linkedIncident = rec.activeIncident?.takeIf { it.id == latest.incidentId }
                return handleTriggeredOutcome(
                    timer = latest,
                    incident = linkedIncident,
                    conflict = rec.conflict,
                )
            }
            notifier.dismissTimerNotification()
            return CoordinatorOutcome.ResolvedClosed(trackedTimerId ?: latest?.id)
        }

        if (!trackedTimerId.isNullOrBlank() && openTimer.id != trackedTimerId) {
            alarmGateway.cancelAllForTimer(trackedTimerId)
        }

        return when (openTimer.status) {
            SafeTimerStatus.ACTIVE -> {
                val expiresMs = SafeTimerClock.parseIsoEpochMs(openTimer.expiresAt)
                val isExpiredOnServer = serverNowMs != null && expiresMs != null && serverNowMs >= expiresMs
                if (!isExpiredOnServer) {
                    scheduleActiveTimer(openTimer, rec.serverClockOffsetMs)
                } else {
                    transitionActiveToExpiryPending(openTimer, rec.serverClockOffsetMs)
                }
            }

            SafeTimerStatus.EXPIRY_PENDING -> {
                val windowMs = SafeTimerClock.parseIsoEpochMs(openTimer.pinWindowExpiresAt)
                val isWindowElapsed = serverNowMs != null && windowMs != null && serverNowMs >= windowMs
                if (preferEnterPending || !isWindowElapsed) {
                    scheduleExpiryPendingTimer(openTimer, rec.serverClockOffsetMs)
                } else {
                    triggerExpiredPinWindow(openTimer, rec.serverClockOffsetMs)
                }
            }

            SafeTimerStatus.CANCELLED -> {
                alarmGateway.cancelAllForTimer(openTimer.id)
                workScheduler.cancelDeferredReconcile()
                notifier.dismissTimerNotification()
                CoordinatorOutcome.ResolvedClosed(openTimer.id)
            }

            SafeTimerStatus.TRIGGERED -> {
                alarmGateway.cancelAllForTimer(openTimer.id)
                workScheduler.cancelDeferredReconcile()
                handleTriggeredOutcome(
                    timer = openTimer,
                    incident = rec.activeIncident?.takeIf { it.id == openTimer.incidentId },
                    conflict = rec.conflict,
                )
            }
        }
    }

    private fun transitionActiveToExpiryPending(
        activeTimer: SafeTimer,
        fallbackOffsetMs: Long,
    ): CoordinatorOutcome {
        return when (val res = repository.enterExpiryPending(activeTimer.id)) {
            is SafeTimerResult.Success -> {
                val updated = res.value.timer ?: activeTimer
                val offset = res.value.serverClockOffsetMs ?: fallbackOffsetMs
                when (updated.status) {
                    SafeTimerStatus.EXPIRY_PENDING -> scheduleExpiryPendingTimer(updated, offset)
                    SafeTimerStatus.ACTIVE -> scheduleActiveTimer(updated, offset)
                    SafeTimerStatus.CANCELLED -> {
                        alarmGateway.cancelAllForTimer(updated.id)
                        notifier.dismissTimerNotification()
                        CoordinatorOutcome.ResolvedClosed(updated.id)
                    }
                    SafeTimerStatus.TRIGGERED -> handleTriggeredOutcome(
                        timer = updated,
                        incident = res.value.incident,
                        conflict = res.value.conflict,
                    )
                }
            }
            is SafeTimerResult.Failure -> {
                if (res.error.code == SafeTimerErrorCode.STATE_CONFLICT && res.error.timer != null) {
                    val serverTimer = res.error.timer
                    val offset = res.error.serverClockOffsetMs ?: fallbackOffsetMs
                    return when (serverTimer.status) {
                        SafeTimerStatus.ACTIVE -> scheduleActiveTimer(serverTimer, offset)
                        SafeTimerStatus.EXPIRY_PENDING -> scheduleExpiryPendingTimer(serverTimer, offset)
                        else -> {
                            alarmGateway.cancelAllForTimer(serverTimer.id)
                            notifier.dismissTimerNotification()
                            CoordinatorOutcome.ResolvedClosed(serverTimer.id)
                        }
                    }
                }
                stateStore.updatePendingAction(SafeTimerPendingAction.ENTER_EXPIRY_PENDING)
                workScheduler.enqueueDeferredReconcile()
                CoordinatorOutcome.DeferredForRetry(res.error.message)
            }
        }
    }

    private fun triggerExpiredPinWindow(
        pendingTimer: SafeTimer,
        fallbackOffsetMs: Long,
    ): CoordinatorOutcome {
        return when (val res = repository.triggerTimer(pendingTimer.id)) {
            is SafeTimerResult.Success -> {
                val data = res.value
                val timer = data.timer ?: pendingTimer
                val offset = data.serverClockOffsetMs ?: fallbackOffsetMs
                if (data.enteredExpiryPending && !data.triggered) {
                    return scheduleExpiryPendingTimer(timer, offset)
                }
                alarmGateway.cancelAllForTimer(timer.id)
                workScheduler.cancelDeferredReconcile()
                stateStore.clearTimerState()
                handleTriggeredOutcome(
                    timer = timer,
                    incident = data.incident,
                    conflict = data.conflict,
                    duplicatePrevented = data.duplicatePrevented,
                )
            }
            is SafeTimerResult.Failure -> {
                if (res.error.code == SafeTimerErrorCode.STATE_CONFLICT && res.error.timer != null) {
                    val serverTimer = res.error.timer
                    val offset = res.error.serverClockOffsetMs ?: fallbackOffsetMs
                    return when (serverTimer.status) {
                        SafeTimerStatus.EXPIRY_PENDING -> scheduleExpiryPendingTimer(serverTimer, offset)
                        SafeTimerStatus.ACTIVE -> scheduleActiveTimer(serverTimer, offset)
                        else -> {
                            alarmGateway.cancelAllForTimer(serverTimer.id)
                            notifier.dismissTimerNotification()
                            CoordinatorOutcome.ResolvedClosed(serverTimer.id)
                        }
                    }
                }
                stateStore.updatePendingAction(SafeTimerPendingAction.TRIGGER)
                workScheduler.enqueueDeferredReconcile()
                CoordinatorOutcome.DeferredForRetry(res.error.message)
            }
        }
    }

    private fun scheduleActiveTimer(timer: SafeTimer, offsetMs: Long): CoordinatorOutcome {
        alarmGateway.cancelAlarm(timer.id, SafeTimerAlarmPhase.PIN_WINDOW_EXPIRY)
        val scheduleRes = alarmGateway.scheduleAlarm(
            timerId = timer.id,
            phase = SafeTimerAlarmPhase.EXPIRY,
            deadlineIso = timer.expiresAt,
            serverClockOffsetMs = offsetMs,
        )
        workScheduler.cancelDeferredReconcile()

        val expiresMs = SafeTimerClock.parseIsoEpochMs(timer.expiresAt)
        val localWallDeadlineMs = expiresMs?.let { it - offsetMs }
        val exactMissing = scheduleRes !is AlarmScheduleResult.ScheduledExact
        notifier.showActiveTimer(
            timerId = timer.id,
            deadlineLocalWallMs = localWallDeadlineMs,
            exactScheduleMissing = exactMissing,
        )
        return CoordinatorOutcome.ActiveScheduled(timer = timer, scheduleResult = scheduleRes)
    }

    private fun scheduleExpiryPendingTimer(timer: SafeTimer, offsetMs: Long): CoordinatorOutcome {
        alarmGateway.cancelAlarm(timer.id, SafeTimerAlarmPhase.EXPIRY)
        val windowIso = timer.pinWindowExpiresAt ?: timer.expiresAt
        val scheduleRes = alarmGateway.scheduleAlarm(
            timerId = timer.id,
            phase = SafeTimerAlarmPhase.PIN_WINDOW_EXPIRY,
            deadlineIso = windowIso,
            serverClockOffsetMs = offsetMs,
        )
        workScheduler.cancelDeferredReconcile()

        val windowMs = SafeTimerClock.parseIsoEpochMs(windowIso)
        val localWallDeadlineMs = windowMs?.let { it - offsetMs }
        val exactMissing = scheduleRes !is AlarmScheduleResult.ScheduledExact
        notifier.showExpiryPendingTimer(
            timerId = timer.id,
            windowDeadlineLocalWallMs = localWallDeadlineMs,
            exactScheduleMissing = exactMissing,
        )
        return CoordinatorOutcome.EnteredExpiryPending(timer = timer, scheduleResult = scheduleRes)
    }

    private fun handleTriggeredOutcome(
        timer: SafeTimer,
        incident: SosIncident?,
        conflict: SafeTimerIncidentConflict?,
        duplicatePrevented: Boolean = false,
    ): CoordinatorOutcome {
        if (incident != null) {
            notifier.showTriggeredSosOutcome(timer.id, incident.id)
            return CoordinatorOutcome.TriggeredSos(
                timer = timer,
                incident = incident,
                duplicatePrevented = duplicatePrevented,
            )
        }
        if (conflict != null && conflict.hasConflict) {
            notifier.showConflictOutcome(timer.id, conflict)
            return CoordinatorOutcome.ConflictRecorded(timer = timer, conflict = conflict)
        }
        notifier.dismissTimerNotification()
        return CoordinatorOutcome.ResolvedClosed(timer.id)
    }
}

object SafeTimerRuntime {
    fun createCoordinator(context: Context): SafeTimerCoordinator {
        val appContext = context.applicationContext
        val deviceStateStore = SharedPrefsDeviceStateStore(appContext)
        val authRepo = SupabaseAuthRepository.create(appContext)
        val safetyPinRepo = SafetyPinRepository.create(authRepo, deviceStateStore)
        val timerStateStore = SharedPrefsSafeTimerStateStore(appContext)
        val timerRepo = SafeTimerRepository.create(authRepo, safetyPinRepo, timerStateStore)

        return SafeTimerCoordinator(
            repository = timerRepo,
            stateStore = timerStateStore,
            alarmGateway = SafeTimerAlarmScheduler(appContext),
            notifier = AndroidSafeTimerNotifier(appContext),
            workScheduler = WorkManagerReconcileScheduler(appContext),
            sessionChecker = SafeTimerSessionChecker {
                if (BuildConfig.SUPABASE_URL.isBlank() || BuildConfig.SUPABASE_ANON_KEY.isBlank()) {
                    return@SafeTimerSessionChecker SessionCheckStatus.TRANSIENT_FAILURE
                }
                when (authRepo.restoreSession()) {
                    is AuthResult.SignedIn -> {
                        if (authRepo.getFreshAccessToken().isNullOrBlank()) {
                            SessionCheckStatus.UNAUTHENTICATED
                        } else {
                            SessionCheckStatus.AUTHENTICATED
                        }
                    }
                    is AuthResult.SignedOut,
                    is AuthResult.ConfirmationRequired,
                    -> SessionCheckStatus.UNAUTHENTICATED
                    is AuthResult.Error -> SessionCheckStatus.TRANSIENT_FAILURE
                }
            },
        )
    }
}
