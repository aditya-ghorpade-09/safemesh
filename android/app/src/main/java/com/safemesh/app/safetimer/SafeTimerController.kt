package com.safemesh.app.safetimer

import android.content.Intent
import com.safemesh.app.data.PersistedSafeTimerState
import com.safemesh.app.data.SafeTimer
import com.safemesh.app.data.SafeTimerClock
import com.safemesh.app.data.SafeTimerError
import com.safemesh.app.data.SafeTimerErrorCode
import com.safemesh.app.data.SafeTimerIncidentConflict
import com.safemesh.app.data.SafeTimerPendingAction
import com.safemesh.app.data.SafeTimerPinPrerequisite
import com.safemesh.app.data.SafeTimerRepository
import com.safemesh.app.data.SafeTimerResponse
import com.safemesh.app.data.SafeTimerResult
import com.safemesh.app.data.SafeTimerStateStore
import com.safemesh.app.data.SafeTimerStatus
import com.safemesh.app.data.SosIncident
import com.safemesh.app.fcm.SafeMeshNotificationManager
import com.safemesh.app.location.CapturedSosLocation
import java.util.concurrent.Executor

object SafeTimerPresets {
    val PRESET_MINUTES = listOf(5, 10, 15, 30, 60)
    val EXTENSION_MINUTES = listOf(5, 10, 15)
    const val MIN_CUSTOM_MINUTES = 1
    const val MAX_CUSTOM_MINUTES = 1_440

    fun validateCustomMinutes(input: String): Int? {
        val trimmed = input.trim()
        val parsed = trimmed.toIntOrNull() ?: return null
        return if (parsed in MIN_CUSTOM_MINUTES..MAX_CUSTOM_MINUTES) parsed else null
    }
}

data class SafeTimerDeepLinkTarget(
    val openSafeTimer: Boolean,
    val timerId: String? = null,
    val incidentId: String? = null,
    val triggerSource: String? = null,
)

object SafeTimerDeepLinkParser {
    fun parse(intent: Intent?): SafeTimerDeepLinkTarget {
        if (intent == null) return SafeTimerDeepLinkTarget(openSafeTimer = false)
        return resolveTarget(
            openTimerExtra = intent.getBooleanExtra(SafeMeshNotificationManager.EXTRA_OPEN_SAFE_TIMER, false),
            timerIdExtra = intent.getStringExtra(SafeMeshNotificationManager.EXTRA_SAFE_TIMER_ID),
            incidentIdExtra = intent.getStringExtra(SafeMeshNotificationManager.EXTRA_INCIDENT_ID),
            triggerSourceExtra = intent.getStringExtra(SafeMeshNotificationManager.EXTRA_TRIGGER_SOURCE),
        )
    }

    fun resolveTarget(
        openTimerExtra: Boolean,
        timerIdExtra: String?,
        incidentIdExtra: String?,
        triggerSourceExtra: String?,
    ): SafeTimerDeepLinkTarget {
        val timerId = timerIdExtra?.trim()?.takeIf { it.isNotEmpty() }
        val incidentId = incidentIdExtra?.trim()?.takeIf { it.isNotEmpty() }
        val triggerSource = triggerSourceExtra?.trim()?.takeIf { it.isNotEmpty() }

        return SafeTimerDeepLinkTarget(
            openSafeTimer = openTimerExtra || timerId != null,
            timerId = timerId,
            incidentId = incidentId,
            triggerSource = triggerSource,
        )
    }
}

data class SafeTimerUiState(
    val isLoading: Boolean = false,
    val isSubmitting: Boolean = false,
    val pinPrerequisite: SafeTimerPinPrerequisite? = null,
    val canScheduleExactAlarms: Boolean = true,
    val hasExactAlarmFallback: Boolean = false,
    val openTimer: SafeTimer? = null,
    val latestTimer: SafeTimer? = null,
    val activeIncident: SosIncident? = null,
    val conflict: SafeTimerIncidentConflict? = null,
    val serverClockOffsetMs: Long = 0L,
    val cancelledConfirmationMessage: String? = null,
    val statusErrorMessage: String? = null,
    val pinErrorMessage: String? = null,
    val pinRateLimitedUntil: String? = null,
    val showCancelPinEntry: Boolean = false,
)

/**
 * Coordinates interactive Safe Timer UI flows on top of [SafeTimerRepository],
 * [SafeTimerCoordinator], [SafeTimerStateStore], and [SafeTimerAlarmGateway].
 * Never stores, logs, or locally verifies Safety PINs.
 */
class SafeTimerController(
    private val repository: SafeTimerRepository,
    private val coordinator: SafeTimerCoordinator,
    private val stateStore: SafeTimerStateStore,
    private val exactAlarmChecker: () -> Boolean,
    private val optionalLocationProvider: () -> CapturedSosLocation?,
    private val backgroundExecutor: Executor,
    private val mainDispatcher: (() -> Unit) -> Unit,
    private val onStateChanged: (SafeTimerUiState) -> Unit,
    private val onActiveIncidentObserved: (SosIncident) -> Unit = {},
) {
    @Volatile
    var currentState: SafeTimerUiState = SafeTimerUiState(
        canScheduleExactAlarms = exactAlarmChecker(),
    )
        private set

    fun onScreenOpened() {
        refreshFromBackend(preserveCancellationBanner = false)
    }

    fun refreshOnResumeOrSignIn() {
        refreshFromBackend(preserveCancellationBanner = true)
    }

    fun openCancelPinEntry() {
        val open = currentState.openTimer ?: return
        if (!open.status.isOpen) return
        updateState(
            currentState.copy(
                showCancelPinEntry = true,
                pinErrorMessage = null,
            ),
        )
    }

    fun dismissCancelPinEntry() {
        updateState(
            currentState.copy(
                showCancelPinEntry = false,
                pinErrorMessage = null,
            ),
        )
    }

    fun refreshPinPrerequisiteOnly() {
        if (currentState.isLoading || currentState.isSubmitting) return
        updateState(
            currentState.copy(
                isLoading = true,
                canScheduleExactAlarms = exactAlarmChecker(),
            ),
        )
        backgroundExecutor.execute {
            val prereq = repository.checkPinPrerequisite()
            postToMain {
                updateState(
                    currentState.copy(
                        isLoading = false,
                        pinPrerequisite = prereq,
                        canScheduleExactAlarms = exactAlarmChecker(),
                    ),
                )
            }
        }
    }

    fun startTimer(durationSeconds: Int) {
        if (currentState.isLoading || currentState.isSubmitting) return
        if (durationSeconds <= 0) {
            updateState(
                currentState.copy(statusErrorMessage = "Duration must be greater than 0 minutes."),
            )
            return
        }

        val previousTimerId = stateStore.getTimerState()?.timerId
        updateState(
            currentState.copy(
                isSubmitting = true,
                statusErrorMessage = null,
                pinErrorMessage = null,
                cancelledConfirmationMessage = null,
                canScheduleExactAlarms = exactAlarmChecker(),
            ),
        )

        backgroundExecutor.execute {
            // Always verify PIN prerequisite freshly before attempting timer start.
            when (val prereq = repository.checkPinPrerequisite()) {
                is SafeTimerPinPrerequisite.PinNotConfigured -> {
                    postToMain {
                        updateState(
                            currentState.copy(
                                isSubmitting = false,
                                pinPrerequisite = prereq,
                                statusErrorMessage =
                                    "Set up a Safety PIN before starting a Safe Timer so you can cancel safely.",
                            ),
                        )
                    }
                    return@execute
                }
                is SafeTimerPinPrerequisite.CheckFailed -> {
                    postToMain {
                        updateState(
                            currentState.copy(
                                isSubmitting = false,
                                pinPrerequisite = prereq,
                                statusErrorMessage = prereq.message,
                            ),
                        )
                    }
                    return@execute
                }
                is SafeTimerPinPrerequisite.Ready -> Unit
            }

            val location = runCatching { optionalLocationProvider() }.getOrNull()
            when (val startRes = repository.startTimer(durationSeconds, location)) {
                is SafeTimerResult.Success -> {
                    val outcome = coordinator.syncFromActionResponse(
                        response = startRes.value,
                        previousTimerId = previousTimerId,
                    )
                    val fallbackInexact = isInexactOutcome(outcome)
                    val timer = startRes.value.timer
                    val offset = startRes.value.serverClockOffsetMs ?: currentState.serverClockOffsetMs
                    postToMain {
                        updateState(
                            currentState.copy(
                                isSubmitting = false,
                                pinPrerequisite = SafeTimerPinPrerequisite.Ready,
                                canScheduleExactAlarms = exactAlarmChecker(),
                                hasExactAlarmFallback = fallbackInexact,
                                openTimer = timer?.takeIf { it.status.isOpen },
                                latestTimer = timer,
                                conflict = null,
                                serverClockOffsetMs = offset,
                                cancelledConfirmationMessage = null,
                                statusErrorMessage = null,
                            ),
                        )
                    }
                }
                is SafeTimerResult.Failure -> {
                    if (startRes.error.code == SafeTimerErrorCode.STATE_CONFLICT) {
                        // Existing open timer already present on server -> reconcile instead of failing/duplicating
                        runReconcileAndPost(
                            clearSubmitting = true,
                            pinPrereq = SafeTimerPinPrerequisite.Ready,
                            preserveCancellationBanner = false,
                        )
                    } else {
                        postToMain {
                            updateState(
                                currentState.copy(
                                    isSubmitting = false,
                                    pinPrerequisite = SafeTimerPinPrerequisite.Ready,
                                    canScheduleExactAlarms = exactAlarmChecker(),
                                    statusErrorMessage = startRes.error.message,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    fun extendTimer(extraSeconds: Int) {
        val timer = currentState.openTimer ?: return
        if (timer.status != SafeTimerStatus.ACTIVE || currentState.isSubmitting || currentState.isLoading) {
            updateState(
                currentState.copy(
                    statusErrorMessage = "Safe Timer can only be extended while active.",
                ),
            )
            return
        }
        if (extraSeconds <= 0) return

        updateState(
            currentState.copy(
                isSubmitting = true,
                statusErrorMessage = null,
                canScheduleExactAlarms = exactAlarmChecker(),
            ),
        )

        backgroundExecutor.execute {
            val location = runCatching { optionalLocationProvider() }.getOrNull()
            when (val extRes = repository.extendTimer(timer.id, extraSeconds, location)) {
                is SafeTimerResult.Success -> {
                    val outcome = coordinator.syncFromActionResponse(extRes.value)
                    val fallbackInexact = isInexactOutcome(outcome)
                    val updated = extRes.value.timer
                    val offset = extRes.value.serverClockOffsetMs ?: currentState.serverClockOffsetMs
                    postToMain {
                        updateState(
                            currentState.copy(
                                isSubmitting = false,
                                canScheduleExactAlarms = exactAlarmChecker(),
                                hasExactAlarmFallback = fallbackInexact,
                                openTimer = updated?.takeIf { it.status.isOpen },
                                latestTimer = updated ?: currentState.latestTimer,
                                serverClockOffsetMs = offset,
                                statusErrorMessage = null,
                            ),
                        )
                    }
                }
                is SafeTimerResult.Failure -> {
                    if (extRes.error.code == SafeTimerErrorCode.STATE_CONFLICT) {
                        runReconcileAndPost(
                            clearSubmitting = true,
                            pinPrereq = currentState.pinPrerequisite,
                            preserveCancellationBanner = true,
                        )
                    } else {
                        postToMain {
                            updateState(
                                currentState.copy(
                                    isSubmitting = false,
                                    statusErrorMessage = extRes.error.message,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Called when local countdown UI reaches zero. Never assumes SOS trigger or local state;
     * reconciles against authoritative backend time and transitions safely.
     */
    fun onLocalCountdownReachedZero() {
        val open = currentState.openTimer ?: return
        if (currentState.isLoading || currentState.isSubmitting) return

        updateState(currentState.copy(isLoading = true))
        backgroundExecutor.execute {
            val outcome = when (open.status) {
                SafeTimerStatus.ACTIVE -> coordinator.handleFirstDeadlineAlarm(open.id)
                SafeTimerStatus.EXPIRY_PENDING -> coordinator.handleSecondDeadlineAlarm(open.id)
                else -> CoordinatorOutcome.NoOpenTimer
            }
            applyCoordinatorRefreshAfterTransition(outcome)
        }
    }

    fun submitCancelWithPin(pin: String) {
        val timer = currentState.openTimer ?: return
        if (!timer.status.isOpen || currentState.isSubmitting) return

        updateState(
            currentState.copy(
                isSubmitting = true,
                pinErrorMessage = null,
                statusErrorMessage = null,
            ),
        )

        backgroundExecutor.execute {
            when (val cancelRes = repository.cancelTimer(timer.id, pin)) {
                is SafeTimerResult.Success -> {
                    val res = cancelRes.value
                    coordinator.syncFromActionResponse(res)
                    val updatedTimer = res.timer
                    postToMain {
                        if (res.cancelled) {
                            updateState(
                                currentState.copy(
                                    isSubmitting = false,
                                    openTimer = null,
                                    latestTimer = updatedTimer,
                                    activeIncident = null,
                                    conflict = null,
                                    cancelledConfirmationMessage =
                                        "Safe Timer cancelled safely after server PIN verification.",
                                    pinErrorMessage = null,
                                    pinRateLimitedUntil = null,
                                    showCancelPinEntry = false,
                                ),
                            )
                        } else if (res.triggered) {
                            val incident = res.incident
                            if (incident != null) {
                                onActiveIncidentObserved(incident)
                            }
                            updateState(
                                currentState.copy(
                                    isSubmitting = false,
                                    openTimer = null,
                                    latestTimer = updatedTimer,
                                    activeIncident = incident,
                                    conflict = res.conflict,
                                    cancelledConfirmationMessage = null,
                                    pinErrorMessage = if (res.pinValid == false) {
                                        "Incorrect Safety PIN triggered immediate Safe Timer escalation."
                                    } else {
                                        null
                                    },
                                    showCancelPinEntry = false,
                                ),
                            )
                        } else {
                            updateState(
                                currentState.copy(
                                    isSubmitting = false,
                                    openTimer = updatedTimer?.takeIf { it.status.isOpen },
                                    latestTimer = updatedTimer,
                                    showCancelPinEntry = false,
                                ),
                            )
                        }
                    }
                }
                is SafeTimerResult.Failure -> {
                    handleCancelFailure(cancelRes.error)
                }
            }
        }
    }

    fun clearOutcomeMessages() {
        updateState(
            currentState.copy(
                cancelledConfirmationMessage = null,
                statusErrorMessage = null,
                pinErrorMessage = null,
            ),
        )
    }

    fun clearOnSignOut(alarmGateway: SafeTimerAlarmGateway, notifier: SafeTimerNotifier) {
        val saved = stateStore.getTimerState()
        val inMemoryOpen = currentState.openTimer
        val openStatus = saved?.status?.takeIf { it.isOpen } ?: inMemoryOpen?.status?.takeIf { it.isOpen }

        if (openStatus != null) {
            // Signing out does NOT cancel the server timer. Preserve local timer metadata,
            // scheduled alarms, and silent notification so expiry handling is never interrupted.
            if (saved == null && inMemoryOpen != null) {
                stateStore.saveTimerState(
                    PersistedSafeTimerState(
                        timerId = inMemoryOpen.id,
                        status = inMemoryOpen.status,
                        expiresAt = inMemoryOpen.expiresAt,
                        pinWindowExpiresAt = inMemoryOpen.pinWindowExpiresAt,
                        serverClockOffsetMs = currentState.serverClockOffsetMs,
                        pendingAction = SafeTimerPendingAction.RECONCILE,
                    ),
                )
            }
            updateState(SafeTimerUiState(canScheduleExactAlarms = exactAlarmChecker()))
            return
        }

        // No open timer -> normal Safe Timer cleanup
        val closedId = saved?.timerId ?: inMemoryOpen?.id
        if (!closedId.isNullOrBlank()) {
            alarmGateway.cancelAllForTimer(closedId)
        }
        stateStore.clearTimerState()
        notifier.dismissTimerNotification()
        updateState(SafeTimerUiState(canScheduleExactAlarms = exactAlarmChecker()))
    }

    private fun handleCancelFailure(error: SafeTimerError) {
        when (error.code) {
            SafeTimerErrorCode.INCORRECT_PIN -> {
                val remText = error.remainingAttempts?.let { " (Remaining attempts: $it)" }.orEmpty()
                postToMain {
                    updateState(
                        currentState.copy(
                            isSubmitting = false,
                            pinErrorMessage = "${error.message}$remText",
                        ),
                    )
                }
            }
            SafeTimerErrorCode.RATE_LIMITED -> {
                val lockSuffix = error.lockedUntil?.let { " Locked until $it." }.orEmpty()
                postToMain {
                    updateState(
                        currentState.copy(
                            isSubmitting = false,
                            pinRateLimitedUntil = error.lockedUntil,
                            pinErrorMessage = "${error.message}$lockSuffix",
                        ),
                    )
                }
            }
            SafeTimerErrorCode.STATE_CONFLICT -> {
                // Window expired or concurrent transition: reconcile server truth before showing final outcome
                runReconcileAndPost(
                    clearSubmitting = true,
                    pinPrereq = currentState.pinPrerequisite,
                    preserveCancellationBanner = false,
                    overrideStatusError = error.message,
                )
            }
            SafeTimerErrorCode.PIN_NOT_CONFIGURED -> {
                postToMain {
                    updateState(
                        currentState.copy(
                            isSubmitting = false,
                            pinPrerequisite = SafeTimerPinPrerequisite.PinNotConfigured,
                            pinErrorMessage = error.message,
                        ),
                    )
                }
            }
            else -> {
                postToMain {
                    updateState(
                        currentState.copy(
                            isSubmitting = false,
                            pinErrorMessage = error.message,
                        ),
                    )
                }
            }
        }
    }

    private fun refreshFromBackend(preserveCancellationBanner: Boolean) {
        if (currentState.isLoading || currentState.isSubmitting) return
        updateState(
            currentState.copy(
                isLoading = true,
                canScheduleExactAlarms = exactAlarmChecker(),
                statusErrorMessage = null,
            ),
        )
        backgroundExecutor.execute {
            val prereq = repository.checkPinPrerequisite()
            runReconcileAndPost(
                clearSubmitting = false,
                pinPrereq = prereq,
                preserveCancellationBanner = preserveCancellationBanner,
            )
        }
    }

    private fun applyCoordinatorRefreshAfterTransition(outcome: CoordinatorOutcome) {
        when (outcome) {
            is CoordinatorOutcome.ActiveScheduled -> {
                runReconcileAndPost(
                    clearSubmitting = false,
                    pinPrereq = currentState.pinPrerequisite,
                    preserveCancellationBanner = false,
                    knownExactFallback = outcome.scheduleResult !is AlarmScheduleResult.ScheduledExact,
                )
            }
            is CoordinatorOutcome.EnteredExpiryPending -> {
                runReconcileAndPost(
                    clearSubmitting = false,
                    pinPrereq = currentState.pinPrerequisite,
                    preserveCancellationBanner = false,
                    knownExactFallback = outcome.scheduleResult !is AlarmScheduleResult.ScheduledExact,
                )
            }
            else -> {
                runReconcileAndPost(
                    clearSubmitting = false,
                    pinPrereq = currentState.pinPrerequisite,
                    preserveCancellationBanner = false,
                )
            }
        }
    }

    private fun runReconcileAndPost(
        clearSubmitting: Boolean,
        pinPrereq: SafeTimerPinPrerequisite?,
        preserveCancellationBanner: Boolean,
        overrideStatusError: String? = null,
        knownExactFallback: Boolean? = null,
    ) {
        val trackedTimerId = stateStore.getTimerState()?.timerId ?: currentState.openTimer?.id
        when (val recRes = repository.reconcile()) {
            is SafeTimerResult.Success -> {
                val rec = recRes.value
                val syncOutcome = coordinator.applyReconcileResult(
                    rec = rec,
                    trackedTimerId = trackedTimerId,
                    preferEnterPending = false,
                )

                val exactFallback = knownExactFallback ?: isInexactOutcome(syncOutcome)
                val open = when (syncOutcome) {
                    is CoordinatorOutcome.ActiveScheduled -> syncOutcome.timer
                    is CoordinatorOutcome.EnteredExpiryPending -> syncOutcome.timer
                    else -> null
                }
                val latest = when (syncOutcome) {
                    is CoordinatorOutcome.TriggeredSos -> syncOutcome.timer ?: rec.latestTimer
                    is CoordinatorOutcome.ConflictRecorded -> syncOutcome.timer ?: rec.latestTimer
                    else -> open ?: rec.latestTimer
                }
                val activeInc = when (syncOutcome) {
                    is CoordinatorOutcome.TriggeredSos -> syncOutcome.incident
                    else -> rec.activeIncident
                }
                val conflict = when (syncOutcome) {
                    is CoordinatorOutcome.ConflictRecorded -> syncOutcome.conflict
                    else -> rec.conflict.takeIf { it.hasConflict }
                }

                postToMain {
                    if (activeInc != null) {
                        onActiveIncidentObserved(activeInc)
                    }
                    val showCancelledBanner = if (open != null) {
                        null
                    } else if (preserveCancellationBanner) {
                        currentState.cancelledConfirmationMessage
                    } else {
                        null
                    }

                    updateState(
                        currentState.copy(
                            isLoading = false,
                            isSubmitting = if (clearSubmitting) false else currentState.isSubmitting,
                            pinPrerequisite = pinPrereq ?: currentState.pinPrerequisite,
                            canScheduleExactAlarms = exactAlarmChecker(),
                            hasExactAlarmFallback = exactFallback,
                            openTimer = open,
                            latestTimer = latest,
                            activeIncident = activeInc,
                            conflict = conflict,
                            serverClockOffsetMs = rec.serverClockOffsetMs,
                            cancelledConfirmationMessage = showCancelledBanner,
                            statusErrorMessage = overrideStatusError,
                            showCancelPinEntry = if (open == null) false else currentState.showCancelPinEntry,
                        ),
                    )
                }
            }
            is SafeTimerResult.Failure -> {
                postToMain {
                    updateState(
                        currentState.copy(
                            isLoading = false,
                            isSubmitting = if (clearSubmitting) false else currentState.isSubmitting,
                            pinPrerequisite = pinPrereq ?: currentState.pinPrerequisite,
                            canScheduleExactAlarms = exactAlarmChecker(),
                            statusErrorMessage = overrideStatusError ?: recRes.error.message,
                        ),
                    )
                }
            }
        }
    }

    private fun isInexactOutcome(outcome: CoordinatorOutcome): Boolean = when (outcome) {
        is CoordinatorOutcome.ActiveScheduled -> outcome.scheduleResult !is AlarmScheduleResult.ScheduledExact
        is CoordinatorOutcome.EnteredExpiryPending -> outcome.scheduleResult !is AlarmScheduleResult.ScheduledExact
        else -> !exactAlarmChecker()
    }

    private fun updateState(next: SafeTimerUiState) {
        currentState = next
        onStateChanged(next)
    }

    private fun postToMain(block: () -> Unit) {
        mainDispatcher(block)
    }
}
