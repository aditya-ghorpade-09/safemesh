package com.safemesh.app

import com.safemesh.app.data.PersistedSafeTimerState
import com.safemesh.app.data.PinStatusFetchResult
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SafeTimer
import com.safemesh.app.data.SafeTimerClock
import com.safemesh.app.data.SafeTimerIncidentConflict
import com.safemesh.app.data.SafeTimerPendingAction
import com.safemesh.app.data.SafeTimerRepository
import com.safemesh.app.data.SafeTimerResponse
import com.safemesh.app.data.SafeTimerStateStore
import com.safemesh.app.data.SafeTimerStatus
import com.safemesh.app.data.SafetyPinStatus
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.safetimer.AlarmScheduleResult
import com.safemesh.app.safetimer.CoordinatorOutcome
import com.safemesh.app.safetimer.ReconcileWorkScheduler
import com.safemesh.app.safetimer.SafeTimerAlarmGateway
import com.safemesh.app.safetimer.SafeTimerAlarmPhase
import com.safemesh.app.safetimer.SafeTimerCoordinator
import com.safemesh.app.safetimer.SafeTimerDeadlineCalculator
import com.safemesh.app.safetimer.SafeTimerNotifier
import com.safemesh.app.safetimer.SafeTimerSessionChecker
import com.safemesh.app.safetimer.SafeTimerSystemReceiver
import com.safemesh.app.safetimer.SessionCheckStatus
import com.safemesh.app.safetimer.executeBroadcastSafely
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeCoordinatorTransport : SupabaseRestTransport {
    val actions = mutableListOf<String>()
    val queue = ArrayDeque<(String?) -> RestResponse>()

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        val action = jsonBody?.let { runCatching { JSONObject(it).optString("action", "") }.getOrNull() }.orEmpty()
        actions.add(action)
        val handler = queue.removeFirstOrNull() ?: error("No response queued for $action")
        return handler(jsonBody)
    }
}

private class RecordingStateStore : SafeTimerStateStore {
    private var state: PersistedSafeTimerState? = null

    override fun saveTimerState(state: PersistedSafeTimerState) {
        this.state = state
    }

    override fun getTimerState(): PersistedSafeTimerState? = state

    override fun updatePendingAction(pendingAction: SafeTimerPendingAction?) {
        state = state?.copy(pendingAction = pendingAction)
    }

    override fun clearTimerState() {
        state = null
    }
}

private class RecordingAlarmGateway(
    var exactAllowed: Boolean = true,
    private val wallNowProvider: () -> Long,
    private val elapsedNowProvider: () -> Long,
) : SafeTimerAlarmGateway {
    val scheduled = mutableListOf<Triple<String, SafeTimerAlarmPhase, Long>>()
    val cancelled = mutableListOf<Pair<String, SafeTimerAlarmPhase>>()

    override fun canScheduleExactAlarms(): Boolean = exactAllowed

    override fun scheduleAlarm(
        timerId: String,
        phase: SafeTimerAlarmPhase,
        deadlineIso: String,
        serverClockOffsetMs: Long,
    ): AlarmScheduleResult {
        val timing = SafeTimerDeadlineCalculator.computeTiming(
            deadlineIso = deadlineIso,
            wallNowMs = wallNowProvider(),
            elapsedNowMs = elapsedNowProvider(),
            serverClockOffsetMs = serverClockOffsetMs,
        ) ?: return AlarmScheduleResult.InvalidDeadline(timerId, phase)

        scheduled.add(Triple(timerId, phase, timing.triggerAtElapsedMs))
        return if (exactAllowed) {
            AlarmScheduleResult.ScheduledExact(timerId, phase, timing.triggerAtElapsedMs, timing.delayMs)
        } else {
            AlarmScheduleResult.ScheduledInexact(
                timerId,
                phase,
                timing.triggerAtElapsedMs,
                timing.delayMs,
                "Exact alarm permission not granted",
            )
        }
    }

    override fun cancelAlarm(timerId: String, phase: SafeTimerAlarmPhase) {
        cancelled.add(timerId to phase)
    }

    override fun cancelAllForTimer(timerId: String) {
        cancelled.add(timerId to SafeTimerAlarmPhase.EXPIRY)
        cancelled.add(timerId to SafeTimerAlarmPhase.PIN_WINDOW_EXPIRY)
    }
}

private class RecordingNotifier : SafeTimerNotifier {
    var activeCalls = mutableListOf<Triple<String, Long?, Boolean>>()
    var pendingCalls = mutableListOf<Triple<String, Long?, Boolean>>()
    var triggeredSosCalls = mutableListOf<Pair<String, String>>()
    var conflictCalls = mutableListOf<Pair<String, SafeTimerIncidentConflict>>()
    var dismissCount = 0

    override fun showActiveTimer(timerId: String, deadlineLocalWallMs: Long?, exactScheduleMissing: Boolean) {
        activeCalls.add(Triple(timerId, deadlineLocalWallMs, exactScheduleMissing))
    }

    override fun showExpiryPendingTimer(
        timerId: String,
        windowDeadlineLocalWallMs: Long?,
        exactScheduleMissing: Boolean,
    ) {
        pendingCalls.add(Triple(timerId, windowDeadlineLocalWallMs, exactScheduleMissing))
    }

    override fun showTriggeredSosOutcome(timerId: String, incidentId: String) {
        triggeredSosCalls.add(timerId to incidentId)
    }

    override fun showConflictOutcome(timerId: String, conflict: SafeTimerIncidentConflict) {
        conflictCalls.add(timerId to conflict)
    }

    override fun dismissTimerNotification() {
        dismissCount += 1
    }
}

private class RecordingWorkScheduler : ReconcileWorkScheduler {
    var enqueueCount = 0
    var cancelCount = 0

    override fun enqueueDeferredReconcile() {
        enqueueCount += 1
    }

    override fun cancelDeferredReconcile() {
        cancelCount += 1
    }
}

class SafeTimerCoordinatorTest {

    private fun timerJson(
        id: String = "timer-1",
        status: String = "active",
        durationSeconds: Int = 300,
        extensionCount: Int = 0,
        expiresAt: String = "2026-12-25T10:05:00Z",
        pinWindowExpiresAt: String? = null,
        incidentId: String? = null,
        conflictIncidentId: String? = null,
        conflictRecordedAt: String? = null,
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("citizen_id", "user-1")
        put("status", status)
        put("duration_seconds", durationSeconds)
        put("extension_count", extensionCount)
        put("expires_at", expiresAt)
        put("pin_window_expires_at", pinWindowExpiresAt ?: JSONObject.NULL)
        put("incident_id", incidentId ?: JSONObject.NULL)
        put("conflict_incident_id", conflictIncidentId ?: JSONObject.NULL)
        put("conflict_recorded_at", conflictRecordedAt ?: JSONObject.NULL)
    }

    private fun makeEnv(
        wallNowIso: String = "2026-12-25T10:00:00Z",
        elapsedMs: Long = 50_000L,
        exactAllowed: Boolean = true,
        sessionStatus: SessionCheckStatus = SessionCheckStatus.AUTHENTICATED,
    ): TestEnv {
        var wallMs = SafeTimerClock.parseIsoEpochMs(wallNowIso)!!
        var elapsed = elapsedMs
        var currentSession = sessionStatus
        val transport = FakeCoordinatorTransport()
        val store = RecordingStateStore()
        val alarms = RecordingAlarmGateway(
            exactAllowed = exactAllowed,
            wallNowProvider = { wallMs },
            elapsedNowProvider = { elapsed },
        )
        val notifier = RecordingNotifier()
        val work = RecordingWorkScheduler()
        val repo = SafeTimerRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = {
                if (currentSession == SessionCheckStatus.AUTHENTICATED) "jwt-1" else null
            },
            pinStatusChecker = { PinStatusFetchResult.Loaded(SafetyPinStatus(true)) },
            stateStore = store,
            clockMsProvider = { wallMs },
        )
        val coordinator = SafeTimerCoordinator(
            repository = repo,
            stateStore = store,
            alarmGateway = alarms,
            notifier = notifier,
            workScheduler = work,
            sessionChecker = SafeTimerSessionChecker { currentSession },
            wallNowProvider = { wallMs },
        )
        return TestEnv(
            transport = transport,
            store = store,
            alarms = alarms,
            notifier = notifier,
            work = work,
            coordinator = coordinator,
            setWallNow = { iso -> wallMs = SafeTimerClock.parseIsoEpochMs(iso)!! },
            setSession = { s -> currentSession = s },
        )
    }

    private data class TestEnv(
        val transport: FakeCoordinatorTransport,
        val store: RecordingStateStore,
        val alarms: RecordingAlarmGateway,
        val notifier: RecordingNotifier,
        val work: RecordingWorkScheduler,
        val coordinator: SafeTimerCoordinator,
        val setWallNow: (String) -> Unit,
        val setSession: (SessionCheckStatus) -> Unit,
    )

    @Test
    fun deadlineCalculationUsesServerOffsetAndRemainsImmuneToWallClockChanges() {
        // Verify PostgreSQL to_jsonb TIMESTAMPTZ format (+00:00 with microseconds) as well as ISO 'Z'
        val pgServerNow = "2026-12-25T10:00:20.123456+00:00"
        val zServerNow = "2026-12-25T10:00:20Z"
        assertNotNull(SafeTimerClock.parseIsoEpochMs(pgServerNow))
        assertEquals(
            SafeTimerClock.parseIsoEpochMs(zServerNow)!! + 123L,
            SafeTimerClock.parseIsoEpochMs(pgServerNow),
        )
        assertNull(SafeTimerClock.parseIsoEpochMs("not-a-timestamp"))
        assertNull(SafeTimerClock.computeClockOffsetMs(null, 1000L))

        val deviceWall = SafeTimerClock.parseIsoEpochMs("2026-12-25T10:00:00Z")!!
        val offset = SafeTimerClock.computeClockOffsetMs(zServerNow, deviceWall)!!
        assertEquals(20_000L, offset)

        // Deadline is 10:05:20Z server time -> 5 minutes (300_000 ms) from serverNow regardless of wall skew
        val timing = SafeTimerDeadlineCalculator.computeTiming(
            deadlineIso = "2026-12-25T10:05:20.000000+00:00",
            wallNowMs = deviceWall,
            elapsedNowMs = 1_000_000L,
            serverClockOffsetMs = offset,
        )
        assertNotNull(timing)
        assertEquals(300_000L, timing!!.delayMs)
        assertEquals(1_300_000L, timing.triggerAtElapsedMs)
    }

    @Test
    fun activeSchedulingExtensionCancellationAndExactPermissionUnavailableAreHandled() {
        val env = makeEnv(exactAllowed = false)

        // Active timer with exact permission unavailable -> ScheduledInexact + ongoing notification flags it
        val activeTimer = SafeTimer(
            id = "timer-1",
            citizenId = "user-1",
            status = SafeTimerStatus.ACTIVE,
            durationSeconds = 300,
            extensionCount = 0,
            expiresAt = "2026-12-25T10:05:00Z",
        )
        val scheduled = env.coordinator.syncFromActionResponse(
            SafeTimerResponse(
                action = "start",
                serverNow = "2026-12-25T10:00:00Z",
                serverClockOffsetMs = 0L,
                timer = activeTimer,
            ),
            previousTimerId = "timer-old",
        )
        assertTrue(scheduled is CoordinatorOutcome.ActiveScheduled)
        assertTrue((scheduled as CoordinatorOutcome.ActiveScheduled).scheduleResult is AlarmScheduleResult.ScheduledInexact)
        assertTrue(env.alarms.cancelled.any { it.first == "timer-old" })
        assertTrue(env.notifier.activeCalls.last().third)

        // Extension reschedules EXPIRY alarm cleanly
        env.alarms.exactAllowed = true
        val extendedTimer = activeTimer.copy(extensionCount = 1, expiresAt = "2026-12-25T10:10:00Z")
        val extOut = env.coordinator.syncFromActionResponse(
            SafeTimerResponse(
                action = "extend",
                serverNow = "2026-12-25T10:01:00Z",
                serverClockOffsetMs = 0L,
                timer = extendedTimer,
            ),
        )
        assertTrue(extOut is CoordinatorOutcome.ActiveScheduled)
        assertTrue((extOut as CoordinatorOutcome.ActiveScheduled).scheduleResult is AlarmScheduleResult.ScheduledExact)
        assertEquals(SafeTimerAlarmPhase.EXPIRY, env.alarms.scheduled.last().second)

        // Cancellation cleans up both alarms and dismisses notification
        val cancelOut = env.coordinator.syncFromActionResponse(
            SafeTimerResponse(
                action = "cancel",
                cancelled = true,
                timer = extendedTimer.copy(status = SafeTimerStatus.CANCELLED),
            ),
        )
        assertTrue(cancelOut is CoordinatorOutcome.ResolvedClosed)
        assertEquals(1, env.notifier.dismissCount)
        assertTrue(env.alarms.cancelled.contains("timer-1" to SafeTimerAlarmPhase.EXPIRY))
        assertTrue(env.alarms.cancelled.contains("timer-1" to SafeTimerAlarmPhase.PIN_WINDOW_EXPIRY))
    }

    @Test
    fun expiryTransitionAndSecondDeadlineTriggerWorkOnlyThroughAuthoritativeBackend() {
        val env = makeEnv(wallNowIso = "2026-12-25T10:05:00Z")
        env.store.saveTimerState(
            PersistedSafeTimerState(
                timerId = "timer-1",
                status = SafeTimerStatus.ACTIVE,
                expiresAt = "2026-12-25T10:05:00Z",
            ),
        )

        // 1st deadline: reconcile says active & expired -> enter_expiry_pending -> schedule PIN_WINDOW_EXPIRY + silent notification
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:05:00Z")
                    put("recovered", false)
                    put("open_timer", timerJson(status = "active", expiresAt = "2026-12-25T10:05:00Z"))
                }.toString(),
            )
        }
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:05:00Z")
                    put(
                        "timer",
                        timerJson(
                            status = "expiry_pending",
                            pinWindowExpiresAt = "2026-12-25T10:05:30Z",
                        ),
                    )
                }.toString(),
            )
        }

        val firstRes = env.coordinator.handleFirstDeadlineAlarm("timer-1")
        assertTrue(firstRes is CoordinatorOutcome.EnteredExpiryPending)
        assertEquals(listOf("reconcile", "enter_expiry_pending"), env.transport.actions)
        assertEquals(SafeTimerAlarmPhase.PIN_WINDOW_EXPIRY, env.alarms.scheduled.last().second)
        assertEquals(1, env.notifier.pendingCalls.size)
        assertEquals(0, env.notifier.triggeredSosCalls.size)

        // 2nd deadline at 10:05:30Z: reconcile confirms expiry_pending elapsed -> calls trigger -> notifies SOS
        env.setWallNow("2026-12-25T10:05:30Z")
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:05:30Z")
                    put("recovered", false)
                    put(
                        "open_timer",
                        timerJson(
                            status = "expiry_pending",
                            pinWindowExpiresAt = "2026-12-25T10:05:30Z",
                        ),
                    )
                }.toString(),
            )
        }
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("triggered", true)
                    put("duplicate_prevented", false)
                    put("timer", timerJson(status = "triggered", incidentId = "inc-101"))
                    put(
                        "incident",
                        JSONObject("""{"id":"inc-101","citizen_id":"user-1","status":"active","trigger_source":"safe_timer","location_status":"unavailable","triggered_at":"2026-12-25T10:05:30Z"}"""),
                    )
                }.toString(),
            )
        }

        val secondRes = env.coordinator.handleSecondDeadlineAlarm("timer-1")
        assertTrue(secondRes is CoordinatorOutcome.TriggeredSos)
        assertEquals("inc-101", (secondRes as CoordinatorOutcome.TriggeredSos).incident.id)
        assertEquals("timer-1" to "inc-101", env.notifier.triggeredSosCalls.single())
        assertNull(env.store.getTimerState())
    }

    @Test
    fun staleAndDuplicateAlarmsAreIgnoredWithoutCallingTrigger() {
        val env = makeEnv(wallNowIso = "2026-12-25T10:05:00Z")
        env.store.saveTimerState(
            PersistedSafeTimerState(
                timerId = "timer-current",
                status = SafeTimerStatus.ACTIVE,
                expiresAt = "2026-12-25T10:15:00Z",
            ),
        )

        // Stale timer ID alarm -> rejected locally with zero network requests and alarms cancelled
        val stale = env.coordinator.handleFirstDeadlineAlarm("timer-old")
        assertTrue(stale is CoordinatorOutcome.IgnoredStaleAlarm)
        assertTrue(env.transport.actions.isEmpty())
        assertTrue(env.alarms.cancelled.any { it.first == "timer-old" })

        // Duplicate 1st alarm when server already entered expiry_pending -> schedules 2nd alarm, never triggers
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:05:05Z")
                    put(
                        "open_timer",
                        timerJson(
                            id = "timer-current",
                            status = "expiry_pending",
                            pinWindowExpiresAt = "2026-12-25T10:05:35Z",
                        ),
                    )
                }.toString(),
            )
        }
        val dup = env.coordinator.handleFirstDeadlineAlarm("timer-current")
        assertTrue(dup is CoordinatorOutcome.EnteredExpiryPending)
        assertEquals(listOf("reconcile"), env.transport.actions)
    }

    @Test
    fun rebootRecoveryOfflineMissingSessionAndConflictWithNullIncidentWorkSafely() {
        val env = makeEnv(
            wallNowIso = "2026-12-25T10:20:00Z",
            sessionStatus = SessionCheckStatus.UNAUTHENTICATED,
        )
        env.store.saveTimerState(
            PersistedSafeTimerState(
                timerId = "timer-reboot",
                status = SafeTimerStatus.EXPIRY_PENDING,
                expiresAt = "2026-12-25T10:05:00Z",
                pinWindowExpiresAt = "2026-12-25T10:05:30Z",
            ),
        )

        // 1. Missing session on boot -> preserves local metadata, sets RECONCILE, does not spin WorkManager while logged out
        val unauth = env.coordinator.handleSystemRecovery()
        assertTrue(unauth is CoordinatorOutcome.DeferredUnauthenticated)
        assertNotNull(env.store.getTimerState())
        assertEquals(SafeTimerPendingAction.RECONCILE, env.store.getTimerState()?.pendingAction)
        assertEquals(0, env.work.enqueueCount)
        assertTrue(env.notifier.triggeredSosCalls.isEmpty())

        // 2. Offline when authenticated -> preserves metadata and retries via WorkManager
        env.setSession(SessionCheckStatus.AUTHENTICATED)
        env.transport.queue.addLast { throw IOException("No network after boot") }
        val offline = env.coordinator.handleSystemRecovery()
        assertTrue(offline is CoordinatorOutcome.DeferredForRetry)
        assertEquals(1, env.work.enqueueCount)
        assertNotNull(env.store.getTimerState())

        // 3. Connectivity returns -> reconcile shows elapsed expiry_pending -> triggers -> backend reports active_incident_conflict & incident=null
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:21:00Z")
                    put(
                        "open_timer",
                        timerJson(
                            id = "timer-reboot",
                            status = "expiry_pending",
                            expiresAt = "2026-12-25T10:05:00Z",
                            pinWindowExpiresAt = "2026-12-25T10:05:30Z",
                        ),
                    )
                }.toString(),
            )
        }
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("triggered", true)
                    put("duplicate_prevented", true)
                    put("active_incident_conflict", true)
                    put("historical_incident_conflict", false)
                    put("conflicting_incident_id", "manual-inc-9")
                    put("conflicting_incident_status", "active")
                    put("conflict_recorded_at", "2026-12-25T10:21:01Z")
                    put(
                        "timer",
                        timerJson(
                            id = "timer-reboot",
                            status = "triggered",
                            conflictIncidentId = "manual-inc-9",
                            conflictRecordedAt = "2026-12-25T10:21:01Z",
                        ),
                    )
                    put("incident", JSONObject.NULL)
                }.toString(),
            )
        }

        val recovered = env.coordinator.handleSystemRecovery()
        assertTrue(recovered is CoordinatorOutcome.ConflictRecorded)
        assertEquals(0, env.notifier.triggeredSosCalls.size)
        assertEquals(1, env.notifier.conflictCalls.size)
        assertEquals("manual-inc-9", env.notifier.conflictCalls.single().second.conflictingIncidentId)
        assertNull(env.store.getTimerState())
    }

    @Test
    fun offlinePastExpiryEnters30sWindowAndReportsInexactWhenExactRevoked() {
        // Phone was offline past expires_at; exact alarm permission was revoked
        val env = makeEnv(
            wallNowIso = "2026-12-25T10:12:00Z",
            exactAllowed = false,
        )
        env.store.saveTimerState(
            PersistedSafeTimerState(
                timerId = "timer-offline",
                status = SafeTimerStatus.ACTIVE,
                expiresAt = "2026-12-25T10:05:00Z",
            ),
        )

        // Server remained 'active' while phone was offline -> must transition through expiry_pending, NOT trigger SOS directly
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:12:00.250000+00:00")
                    put("open_timer", timerJson(id = "timer-offline", status = "active", expiresAt = "2026-12-25T10:05:00+00:00"))
                }.toString(),
            )
        }
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:12:00Z")
                    put(
                        "timer",
                        timerJson(
                            id = "timer-offline",
                            status = "expiry_pending",
                            expiresAt = "2026-12-25T10:05:00+00:00",
                            pinWindowExpiresAt = "2026-12-25T10:12:30+00:00",
                        ),
                    )
                }.toString(),
            )
        }

        val outcome = env.coordinator.handleSystemRecovery()
        assertTrue(outcome is CoordinatorOutcome.EnteredExpiryPending)
        val pendingOut = outcome as CoordinatorOutcome.EnteredExpiryPending
        assertTrue(pendingOut.scheduleResult is AlarmScheduleResult.ScheduledInexact)
        assertEquals(listOf("reconcile", "enter_expiry_pending"), env.transport.actions)
        assertEquals(0, env.notifier.triggeredSosCalls.size)
        assertTrue(env.notifier.pendingCalls.single().third) // exactScheduleMissing == true surfaced honestly
    }

    @Test
    fun receiverHelpersValidateSystemActionsAndAlwaysFinishPendingResultOnErrors() {
        assertTrue(SafeTimerSystemReceiver.isSupportedAction("android.intent.action.BOOT_COMPLETED"))
        assertTrue(SafeTimerSystemReceiver.isSupportedAction("android.intent.action.MY_PACKAGE_REPLACED"))
        assertFalse(SafeTimerSystemReceiver.isSupportedAction("com.evil.SPOOFED_ACTION"))
        assertFalse(SafeTimerSystemReceiver.isSupportedAction(null))

        // Worker exception inside executeBroadcastSafely still runs onFinish
        var finishedOnException = false
        executeBroadcastSafely(
            executor = Executor { r -> r.run() },
            onFinish = { finishedOnException = true },
        ) {
            throw IllegalStateException("Simulated worker failure")
        }
        assertTrue(finishedOnException)

        // Executor rejection still runs onFinish
        var finishedOnReject = false
        executeBroadcastSafely(
            executor = Executor { throw RejectedExecutionException("Executor full") },
            onFinish = { finishedOnReject = true },
        ) {
            error("Should not run")
        }
        assertTrue(finishedOnReject)
    }
}
