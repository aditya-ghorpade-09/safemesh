package com.safemesh.app.data

import com.safemesh.app.location.CancellableScheduledTask

/**
 * UI state for the citizen-side Community Guardian Response card on SOS Active.
 */
data class GuardianResponseUiState(
    val incidentId: String? = null,
    val acceptedCount: Int? = null,
    val isLoading: Boolean = false,
    val hasError: Boolean = false,
    val errorMessage: String? = null,
    val isInactive: Boolean = false,
) {
    fun primaryStatusMessage(): String = when {
        isInactive && acceptedCount == null -> "SOS is no longer active."
        acceptedCount == null && isLoading -> "Checking Guardian responses..."
        acceptedCount == null && hasError -> "Guardian response status temporarily unavailable."
        acceptedCount == 0 -> "Waiting for a nearby Guardian to respond."
        acceptedCount == 1 -> "1 Guardian is responding to your emergency."
        acceptedCount != null && acceptedCount > 1 -> "$acceptedCount Guardians are responding to your emergency."
        else -> "Checking Guardian responses..."
    }
}

/**
 * Scheduling abstraction for periodic and foreground-resumed Guardian count polling.
 */
interface GuardianResponseScheduler {
    fun tryExecuteAsync(task: () -> Unit): Boolean
    fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask
    fun dispatchToMain(task: () -> Unit)
}

/**
 * Coordinates citizen-side accepted Guardian count polling while SOS Active is visible
 * and active in the foreground:
 * - Resets count cleanly when switching active incidents.
 * - Prevents overlapping RPC calls for the current generation.
 * - Retains the last known count across temporary network errors.
 * - Stops polling immediately when backgrounded, navigated away, cancelled/closed, or signed out.
 */
class CitizenGuardianResponseTracker(
    private val fetcher: (incidentId: String) -> GuardianResponseCountResult,
    private val scheduler: GuardianResponseScheduler,
    private val onStateChanged: (GuardianResponseUiState) -> Unit,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) {
    private val lock = Object()

    private var state = GuardianResponseUiState()
    private var generation: Long = 0L
    private var activeFetchGeneration: Long? = null
    private var scheduledPollTask: CancellableScheduledTask? = null

    private var hasSession: Boolean = false
    private var activeIncidentId: String? = null
    private var incidentIsActive: Boolean = false
    private var isForeground: Boolean = false
    private var isScreenActive: Boolean = false

    fun currentState(): GuardianResponseUiState = synchronized(lock) { state }

    fun updateContext(
        hasSession: Boolean,
        incidentId: String?,
        incidentStatus: String?,
        isForeground: Boolean,
        isScreenActive: Boolean,
    ) {
        val normalizedIncidentId = incidentId?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedActive = incidentStatus?.trim() == "active" && normalizedIncidentId != null

        var shouldFetchImmediately = false
        var snapshotToEmit: GuardianResponseUiState? = null

        synchronized(lock) {
            if (!hasSession) {
                val changed = state != GuardianResponseUiState() ||
                    this.hasSession ||
                    activeIncidentId != null ||
                    this.isForeground ||
                    this.isScreenActive
                this.hasSession = false
                activeIncidentId = null
                incidentIsActive = false
                this.isForeground = isForeground
                this.isScreenActive = false
                cancelPendingPollLocked()
                generation += 1L
                activeFetchGeneration = null
                state = GuardianResponseUiState()
                if (changed) {
                    snapshotToEmit = state
                }
            } else {
                val prevForeground = this.isForeground
                val prevScreenActive = this.isScreenActive
                val prevIncidentId = activeIncidentId
                val prevActive = incidentIsActive

                this.hasSession = true
                this.isForeground = isForeground
                this.isScreenActive = isScreenActive

                val incidentSwitched = normalizedIncidentId != prevIncidentId
                val becameClosed = normalizedIncidentId != null && !normalizedActive

                if (incidentSwitched) {
                    cancelPendingPollLocked()
                    generation += 1L
                    activeFetchGeneration = null
                    activeIncidentId = normalizedIncidentId
                    incidentIsActive = normalizedActive
                    state = if (normalizedActive) {
                        GuardianResponseUiState(
                            incidentId = normalizedIncidentId,
                            acceptedCount = null,
                            isLoading = true,
                            hasError = false,
                            errorMessage = null,
                            isInactive = false,
                        )
                    } else {
                        GuardianResponseUiState(
                            incidentId = normalizedIncidentId,
                            acceptedCount = null,
                            isLoading = false,
                            hasError = false,
                            errorMessage = null,
                            isInactive = normalizedIncidentId != null,
                        )
                    }
                    snapshotToEmit = state
                    shouldFetchImmediately = normalizedActive && isForeground && isScreenActive
                } else if (becameClosed || normalizedIncidentId == null) {
                    cancelPendingPollLocked()
                    if (prevActive || state.isLoading || !state.isInactive) {
                        generation += 1L
                        activeFetchGeneration = null
                    }
                    activeIncidentId = normalizedIncidentId
                    incidentIsActive = false
                    val nextInactive = normalizedIncidentId != null && !normalizedActive
                    val nextState = if (nextInactive) {
                        state.copy(isLoading = false, isInactive = true)
                    } else {
                        state.copy(incidentId = null, isLoading = false, isInactive = prevIncidentId != null)
                    }
                    if (nextState != state) {
                        state = nextState
                        snapshotToEmit = state
                    }
                } else {
                    // Same active incident continues.
                    activeIncidentId = normalizedIncidentId
                    incidentIsActive = true
                    val canPollNow = isForeground && isScreenActive
                    if (!canPollNow) {
                        cancelPendingPollLocked()
                        if (state.isLoading) {
                            state = state.copy(isLoading = false)
                            snapshotToEmit = state
                        }
                    } else {
                        val resumedOrEntered = !prevForeground || !prevScreenActive || !prevActive
                        if (resumedOrEntered || (scheduledPollTask == null && activeFetchGeneration != generation)) {
                            if (state.acceptedCount == null && !state.isLoading) {
                                state = state.copy(isLoading = true, isInactive = false)
                                snapshotToEmit = state
                            }
                            shouldFetchImmediately = true
                        }
                    }
                }
            }
        }

        snapshotToEmit?.let { emitted ->
            scheduler.dispatchToMain { onStateChanged(emitted) }
        }
        if (shouldFetchImmediately) {
            triggerFetchIfEligible()
        }
    }

    fun onForegroundResumed() {
        val shouldFetch = synchronized(lock) {
            isForeground = true
            hasSession && incidentIsActive && activeIncidentId != null && isScreenActive
        }
        if (shouldFetch) {
            triggerFetchIfEligible()
        }
    }

    fun refreshNow() {
        triggerFetchIfEligible()
    }

    fun stopAndClear() {
        val emitted = synchronized(lock) {
            cancelPendingPollLocked()
            generation += 1L
            activeFetchGeneration = null
            hasSession = false
            activeIncidentId = null
            incidentIsActive = false
            isScreenActive = false
            state = GuardianResponseUiState()
            state
        }
        scheduler.dispatchToMain { onStateChanged(emitted) }
    }

    private fun triggerFetchIfEligible() {
        val (capturedGen, targetIncidentId) = synchronized(lock) {
            if (!hasSession || !incidentIsActive || !isForeground || !isScreenActive) {
                return
            }
            val id = activeIncidentId ?: return
            if (activeFetchGeneration == generation) {
                // Prevent overlapping requests for the active generation.
                return
            }
            cancelPendingPollLocked()
            activeFetchGeneration = generation
            if (state.acceptedCount == null && !state.isLoading) {
                state = state.copy(isLoading = true)
            }
            generation to id
        }

        val currentSnapshot = synchronized(lock) { state }
        scheduler.dispatchToMain { onStateChanged(currentSnapshot) }

        val scheduled = runCatching {
            scheduler.tryExecuteAsync {
                val result = try {
                    fetcher(targetIncidentId)
                } catch (_: Throwable) {
                    GuardianResponseCountResult.Failed("Unexpected error while checking Guardian responses.")
                }
                handleFetchResult(capturedGen, targetIncidentId, result)
            }
        }.getOrDefault(false)

        if (!scheduled) {
            val nextState = synchronized(lock) {
                if (activeFetchGeneration == capturedGen) {
                    activeFetchGeneration = null
                }
                if (capturedGen == generation && hasSession && incidentIsActive) {
                    state = state.copy(
                        isLoading = false,
                        hasError = true,
                        errorMessage = "Guardian response status temporarily unavailable.",
                    )
                    scheduleNextPollLocked(capturedGen)
                    state
                } else {
                    null
                }
            }
            nextState?.let { emitted ->
                scheduler.dispatchToMain { onStateChanged(emitted) }
            }
        }
    }

    private fun handleFetchResult(
        capturedGen: Long,
        incidentId: String,
        result: GuardianResponseCountResult,
    ) {
        val nextState: GuardianResponseUiState? = synchronized(lock) {
            if (activeFetchGeneration == capturedGen) {
                activeFetchGeneration = null
            }
            if (capturedGen != generation || !hasSession || !incidentIsActive || activeIncidentId != incidentId) {
                return@synchronized null
            }

            when (result) {
                is GuardianResponseCountResult.Count -> {
                    state = GuardianResponseUiState(
                        incidentId = incidentId,
                        acceptedCount = result.acceptedCount.coerceAtLeast(0),
                        isLoading = false,
                        hasError = false,
                        errorMessage = null,
                        isInactive = false,
                    )
                    if (isForeground && isScreenActive) {
                        scheduleNextPollLocked(capturedGen)
                    }
                    state
                }
                is GuardianResponseCountResult.Failed -> {
                    // Retain last successfully fetched acceptedCount across temporary failures.
                    state = state.copy(
                        incidentId = incidentId,
                        isLoading = false,
                        hasError = true,
                        errorMessage = result.message,
                        isInactive = false,
                    )
                    if (!result.isUnauthorized && isForeground && isScreenActive) {
                        scheduleNextPollLocked(capturedGen)
                    }
                    state
                }
            }
        }

        nextState?.let { emitted ->
            scheduler.dispatchToMain { onStateChanged(emitted) }
        }
    }

    private fun scheduleNextPollLocked(expectedGen: Long) {
        cancelPendingPollLocked()
        if (!hasSession || !incidentIsActive || !isForeground || !isScreenActive || expectedGen != generation) {
            return
        }
        scheduledPollTask = scheduler.scheduleDelayed(pollIntervalMs) {
            val shouldRun = synchronized(lock) {
                scheduledPollTask = null
                expectedGen == generation && hasSession && incidentIsActive && isForeground && isScreenActive
            }
            if (shouldRun) {
                triggerFetchIfEligible()
            }
        }
    }

    private fun cancelPendingPollLocked() {
        scheduledPollTask?.cancel()
        scheduledPollTask = null
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 10_000L
    }
}
