package com.safemesh.app

import com.safemesh.app.data.PersistedSafeTimerState
import com.safemesh.app.data.PinStatusFetchResult
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SafeTimerClock
import com.safemesh.app.data.SafeTimerIncidentConflict
import com.safemesh.app.data.SafeTimerPendingAction
import com.safemesh.app.data.SafeTimerPinPrerequisite
import com.safemesh.app.data.SafeTimerRepository
import com.safemesh.app.data.SafeTimerStateStore
import com.safemesh.app.data.SafeTimerStatus
import com.safemesh.app.data.SafetyPinStatus
import com.safemesh.app.data.SosIncident
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.safetimer.AlarmScheduleResult
import com.safemesh.app.safetimer.CoordinatorOutcome
import com.safemesh.app.safetimer.ReconcileWorkScheduler
import com.safemesh.app.safetimer.SafeTimerAlarmGateway
import com.safemesh.app.safetimer.SafeTimerAlarmPhase
import com.safemesh.app.safetimer.SafeTimerController
import com.safemesh.app.safetimer.SafeTimerCoordinator
import com.safemesh.app.safetimer.SafeTimerDeadlineCalculator
import com.safemesh.app.safetimer.SafeTimerDeepLinkParser
import com.safemesh.app.safetimer.SafeTimerNotifier
import com.safemesh.app.safetimer.SafeTimerPresets
import com.safemesh.app.safetimer.SafeTimerSessionChecker
import com.safemesh.app.safetimer.SafeTimerUiState
import com.safemesh.app.safetimer.SessionCheckStatus
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeControllerTransport : SupabaseRestTransport {
    val requests = mutableListOf<Pair<String, String>>()
    val queue = ArrayDeque<(String?) -> RestResponse>()

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        val action = jsonBody?.let { runCatching { JSONObject(it).optString("action", "") }.getOrNull() }.orEmpty()
        requests.add(action to (jsonBody ?: ""))
        val handler = queue.removeFirstOrNull() ?: error("No response queued for $action")
        return handler(jsonBody)
    }
}

private class FakeControllerStateStore : SafeTimerStateStore {
    var state: PersistedSafeTimerState? = null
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

private class FakeControllerAlarmGateway(
    var exactAllowed: Boolean = true,
) : SafeTimerAlarmGateway {
    val scheduled = mutableListOf<Pair<String, SafeTimerAlarmPhase>>()
    val cancelled = mutableListOf<String>()

    override fun canScheduleExactAlarms(): Boolean = exactAllowed

    override fun scheduleAlarm(
        timerId: String,
        phase: SafeTimerAlarmPhase,
        deadlineIso: String,
        serverClockOffsetMs: Long,
    ): AlarmScheduleResult {
        scheduled.add(timerId to phase)
        val timing = SafeTimerDeadlineCalculator.computeTiming(deadlineIso, 1_000L, 1_000L, serverClockOffsetMs)
            ?: return AlarmScheduleResult.InvalidDeadline(timerId, phase)
        return if (exactAllowed) {
            AlarmScheduleResult.ScheduledExact(timerId, phase, timing.triggerAtElapsedMs, timing.delayMs)
        } else {
            AlarmScheduleResult.ScheduledInexact(timerId, phase, timing.triggerAtElapsedMs, timing.delayMs, "Exact denied")
        }
    }

    override fun cancelAlarm(timerId: String, phase: SafeTimerAlarmPhase) {
        cancelled.add("$timerId:${phase.wireValue}")
    }

    override fun cancelAllForTimer(timerId: String) {
        cancelled.add(timerId)
    }
}

private class FakeControllerNotifier : SafeTimerNotifier {
    var lastExactMissing: Boolean? = null
    var dismissCount = 0

    override fun showActiveTimer(timerId: String, deadlineLocalWallMs: Long?, exactScheduleMissing: Boolean) {
        lastExactMissing = exactScheduleMissing
    }
    override fun showExpiryPendingTimer(timerId: String, windowDeadlineLocalWallMs: Long?, exactScheduleMissing: Boolean) {
        lastExactMissing = exactScheduleMissing
    }
    override fun showTriggeredSosOutcome(timerId: String, incidentId: String) {}
    override fun showConflictOutcome(timerId: String, conflict: SafeTimerIncidentConflict) {}
    override fun dismissTimerNotification() {
        dismissCount += 1
    }
}

private class FakeControllerWork : ReconcileWorkScheduler {
    override fun enqueueDeferredReconcile() {}
    override fun cancelDeferredReconcile() {}
}

class SafeTimerControllerTest {

    private fun timerJson(
        id: String = "timer-1",
        status: String = "active",
        durationSeconds: Int = 900,
        extensionCount: Int = 0,
        expiresAt: String = "2026-12-25T10:15:00Z",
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

    private data class Env(
        val transport: FakeControllerTransport,
        val store: FakeControllerStateStore,
        val alarms: FakeControllerAlarmGateway,
        val notifier: FakeControllerNotifier,
        val controller: SafeTimerController,
        val observedIncidents: MutableList<SosIncident>,
        var hasPin: Boolean,
    )

    private fun createEnv(
        initialHasPin: Boolean = true,
        exactAllowed: Boolean = true,
    ): Env {
        val transport = FakeControllerTransport()
        val store = FakeControllerStateStore()
        val alarms = FakeControllerAlarmGateway(exactAllowed = exactAllowed)
        val notifier = FakeControllerNotifier()
        val observedIncidents = mutableListOf<SosIncident>()
        var hasPinFlag = initialHasPin

        val repo = SafeTimerRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-key",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            pinStatusChecker = { PinStatusFetchResult.Loaded(SafetyPinStatus(hasSafetyPin = hasPinFlag)) },
            stateStore = store,
            clockMsProvider = { SafeTimerClock.parseIsoEpochMs("2026-12-25T10:00:00Z")!! },
        )
        val coordinator = SafeTimerCoordinator(
            repository = repo,
            stateStore = store,
            alarmGateway = alarms,
            notifier = notifier,
            workScheduler = FakeControllerWork(),
            sessionChecker = SafeTimerSessionChecker { SessionCheckStatus.AUTHENTICATED },
        )
        lateinit var env: Env
        val controller = SafeTimerController(
            repository = repo,
            coordinator = coordinator,
            stateStore = store,
            exactAlarmChecker = { alarms.canScheduleExactAlarms() },
            optionalLocationProvider = { null },
            backgroundExecutor = Executor { it.run() },
            mainDispatcher = { it() },
            onStateChanged = {},
            onActiveIncidentObserved = { observedIncidents.add(it) },
        )
        env = Env(transport, store, alarms, notifier, controller, observedIncidents, initialHasPin).also {
            // Keep pin checker bound dynamically via wrapper below if needed
        }
        // Rebind controller with dynamic hasPin reader
        val dynamicRepo = SafeTimerRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-key",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            pinStatusChecker = { PinStatusFetchResult.Loaded(SafetyPinStatus(hasSafetyPin = env.hasPin)) },
            stateStore = store,
            clockMsProvider = { SafeTimerClock.parseIsoEpochMs("2026-12-25T10:00:00Z")!! },
        )
        val dynamicCoord = SafeTimerCoordinator(
            repository = dynamicRepo,
            stateStore = store,
            alarmGateway = alarms,
            notifier = notifier,
            workScheduler = FakeControllerWork(),
            sessionChecker = SafeTimerSessionChecker { SessionCheckStatus.AUTHENTICATED },
        )
        val dynamicCtrl = SafeTimerController(
            repository = dynamicRepo,
            coordinator = dynamicCoord,
            stateStore = store,
            exactAlarmChecker = { alarms.canScheduleExactAlarms() },
            optionalLocationProvider = { null },
            backgroundExecutor = Executor { it.run() },
            mainDispatcher = { it() },
            onStateChanged = {},
            onActiveIncidentObserved = { observedIncidents.add(it) },
        )
        return env.copy(controller = dynamicCtrl)
    }

    @Test
    fun pinPrerequisiteBlocksStartWhenNotConfigured() {
        val env = createEnv(initialHasPin = false)
        env.controller.startTimer(900)

        assertTrue(env.transport.requests.isEmpty())
        assertTrue(env.controller.currentState.pinPrerequisite is SafeTimerPinPrerequisite.PinNotConfigured)
        assertNull(env.controller.currentState.openTimer)
        assertNotNull(env.controller.currentState.statusErrorMessage)
    }

    @Test
    fun startSuccessConflict409AndExtensionOnlyWhileActiveWorkCorrectly() {
        val env = createEnv(initialHasPin = true, exactAllowed = false)

        // 1. Start succeeds; exact alarm off -> sets hasExactAlarmFallback = true
        env.transport.queue.addLast {
            RestResponse(
                201,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:00:00Z")
                    put("timer", timerJson(status = "active"))
                }.toString(),
            )
        }
        env.controller.startTimer(900)
        assertEquals(SafeTimerStatus.ACTIVE, env.controller.currentState.openTimer?.status)
        assertFalse(env.controller.currentState.canScheduleExactAlarms)
        assertTrue(env.controller.currentState.hasExactAlarmFallback)

        // 2. Extend succeeds while active
        env.alarms.exactAllowed = true
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:01:00Z")
                    put("timer", timerJson(status = "active", extensionCount = 1, expiresAt = "2026-12-25T10:20:00Z"))
                }.toString(),
            )
        }
        env.controller.extendTimer(300)
        assertEquals(1, env.controller.currentState.openTimer?.extensionCount)
        assertTrue(env.controller.currentState.canScheduleExactAlarms)
        assertFalse(env.controller.currentState.hasExactAlarmFallback)

        // 3. Start returning 409 conflict reconciles existing open timer instead of failing
        env.transport.queue.addLast {
            RestResponse(409, """{"error":"An active or expiry-pending Safe Timer already exists"}""")
        }
        env.transport.queue.addLast {
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:02:00Z")
                    put("open_timer", timerJson(status = "expiry_pending", pinWindowExpiresAt = "2026-12-25T10:02:30Z"))
                }.toString(),
            )
        }
        env.controller.startTimer(300)
        assertEquals(SafeTimerStatus.EXPIRY_PENDING, env.controller.currentState.openTimer?.status)

        // 4. Extend rejected when status is expiry_pending (zero network call made)
        val countBefore = env.transport.requests.size
        env.controller.extendTimer(300)
        assertEquals(countBefore, env.transport.requests.size)
        assertTrue(env.controller.currentState.statusErrorMessage?.contains("only be extended while active") == true)
    }

    @Test
    fun pinCancellationSuccessIncorrectAttempts429LockoutExpiredWindowAndImmediateTrigger() {
        val env = createEnv()
        env.transport.queue.addLast {
            RestResponse(201, JSONObject().apply {
                put("server_now", "2026-12-25T10:00:00Z")
                put("timer", timerJson(status = "active"))
            }.toString())
        }
        env.controller.startTimer(900)

        // 1. Wrong PIN while active -> shows remaining attempts; never persists PIN
        env.transport.queue.addLast {
            RestResponse(403, """{"cancelled":false,"triggered":false,"pin_valid":false,"remaining_attempts":2,"error":"Incorrect Safety PIN"}""")
        }
        env.controller.submitCancelWithPin("9999")
        assertTrue(env.controller.currentState.pinErrorMessage?.contains("Remaining attempts: 2") == true)
        assertFalse(env.store.state.toString().contains("9999"))

        // 2. HTTP 429 lockout -> preserves locked_until
        env.transport.queue.addLast {
            RestResponse(429, """{"cancelled":false,"triggered":false,"rate_limited":true,"locked_until":"2026-12-25T10:10:00Z","error":"Too many failed PIN attempts."}""")
        }
        env.controller.submitCancelWithPin("9999")
        assertEquals("2026-12-25T10:10:00Z", env.controller.currentState.pinRateLimitedUntil)

        // 3. Valid PIN cancellation -> confirmation banner shown
        env.transport.queue.addLast {
            RestResponse(200, JSONObject().apply {
                put("cancelled", true)
                put("triggered", false)
                put("timer", timerJson(status = "cancelled"))
            }.toString())
        }
        env.controller.submitCancelWithPin("1357")
        assertNull(env.controller.currentState.openTimer)
        assertNotNull(env.controller.currentState.cancelledConfirmationMessage)
        assertFalse(env.store.state.toString().contains("1357"))

        // 4. Reconcile into expiry_pending, then expired window (409) reconciles triggered conflict (incident = null)
        env.transport.queue.addLast {
            RestResponse(200, JSONObject().apply {
                put("server_now", "2026-12-25T10:20:00Z")
                put("open_timer", timerJson(id = "timer-2", status = "expiry_pending", pinWindowExpiresAt = "2026-12-25T10:20:30Z"))
            }.toString())
        }
        env.controller.onScreenOpened()
        assertEquals(SafeTimerStatus.EXPIRY_PENDING, env.controller.currentState.openTimer?.status)

        // Expired window (409) -> reconciles & shows conflict with incident=null cleanly
        env.transport.queue.addLast {
            RestResponse(409, """{"cancelled":false,"error":"Safe Timer 30-second PIN cancellation window has expired"}""")
        }
        env.transport.queue.addLast {
            RestResponse(200, JSONObject().apply {
                put("server_now", "2026-12-25T10:20:35Z")
                put("active_incident_conflict", true)
                put("historical_incident_conflict", false)
                put("conflicting_incident_id", "inc-manual-1")
                put("conflicting_incident_status", "active")
                put("open_timer", JSONObject.NULL)
                put("latest_timer", timerJson(id = "timer-2", status = "triggered", conflictIncidentId = "inc-manual-1", conflictRecordedAt = "2026-12-25T10:20:31Z"))
                put("active_incident", JSONObject("""{"id":"inc-manual-1","citizen_id":"user-1","status":"active","trigger_source":"manual_sos","location_status":"unavailable","triggered_at":"2026-12-25T09:55:00Z"}"""))
            }.toString())
        }
        env.controller.submitCancelWithPin("1357")
        assertNull(env.controller.currentState.openTimer)
        assertTrue(env.controller.currentState.conflict?.activeIncidentConflict == true)
        assertEquals("inc-manual-1", env.controller.currentState.conflict?.conflictingIncidentId)

        // 5. Wrong PIN during expiry_pending triggers SOS immediately
        env.transport.queue.addLast {
            RestResponse(201, JSONObject().apply {
                put("server_now", "2026-12-25T10:30:00Z")
                put("timer", timerJson(id = "timer-3", status = "expiry_pending", pinWindowExpiresAt = "2026-12-25T10:30:30Z"))
            }.toString())
        }
        env.controller.startTimer(600)
        env.transport.queue.addLast {
            RestResponse(200, JSONObject().apply {
                put("cancelled", false)
                put("triggered", true)
                put("pin_valid", false)
                put("timer", timerJson(id = "timer-3", status = "triggered", incidentId = "inc-timer-3"))
                put("incident", JSONObject("""{"id":"inc-timer-3","citizen_id":"user-1","status":"active","trigger_source":"safe_timer","location_status":"unavailable","triggered_at":"2026-12-25T10:30:05Z"}"""))
            }.toString())
        }
        env.controller.submitCancelWithPin("0000")
        assertEquals("inc-timer-3", env.controller.currentState.activeIncident?.id)
        assertEquals("inc-timer-3", env.observedIncidents.last().id)
    }

    @Test
    fun deepLinkParsingResumeSignInReconcileAndPresetValidationWork() {
        val target = SafeTimerDeepLinkParser.resolveTarget(
            openTimerExtra = true,
            timerIdExtra = "timer-42",
            incidentIdExtra = null,
            triggerSourceExtra = null,
        )
        assertTrue(target.openSafeTimer)
        assertEquals("timer-42", target.timerId)

        val nonTimerTarget = SafeTimerDeepLinkParser.resolveTarget(
            openTimerExtra = false,
            timerIdExtra = null,
            incidentIdExtra = "inc-1",
            triggerSourceExtra = "manual_sos",
        )
        assertFalse(nonTimerTarget.openSafeTimer)
        assertEquals("inc-1", nonTimerTarget.incidentId)

        assertEquals(listOf(5, 10, 15, 30, 60), SafeTimerPresets.PRESET_MINUTES)
        assertNull(SafeTimerPresets.validateCustomMinutes("0"))
        assertNull(SafeTimerPresets.validateCustomMinutes("1441"))
        assertEquals(45, SafeTimerPresets.validateCustomMinutes("45"))

        val env = createEnv(initialHasPin = true)
        env.transport.queue.addLast {
            RestResponse(200, JSONObject().apply {
                put("server_now", "2026-12-25T11:00:00Z")
                put("open_timer", timerJson(id = "timer-resumed", status = "active", expiresAt = "2026-12-25T11:15:00Z"))
            }.toString())
        }
        env.controller.refreshOnResumeOrSignIn()
        assertEquals("timer-resumed", env.controller.currentState.openTimer?.id)
    }

    @Test
    fun signOutPreservesActiveAndExpiryPendingTimersAndRestoresOrCleansUpOnNextSignIn() {
        val transport = FakeControllerTransport()
        val store = FakeControllerStateStore()
        val alarms = FakeControllerAlarmGateway(exactAllowed = true)
        val notifier = FakeControllerNotifier()
        val work = object : ReconcileWorkScheduler {
            var enqueueCount = 0
            var cancelCount = 0
            override fun enqueueDeferredReconcile() { enqueueCount += 1 }
            override fun cancelDeferredReconcile() { cancelCount += 1 }
        }
        var sessionStatus = SessionCheckStatus.AUTHENTICATED
        val repo = SafeTimerRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-key",
            transport = transport,
            accessTokenProvider = {
                if (sessionStatus == SessionCheckStatus.AUTHENTICATED) "jwt-1" else null
            },
            pinStatusChecker = { PinStatusFetchResult.Loaded(SafetyPinStatus(hasSafetyPin = true)) },
            stateStore = store,
            clockMsProvider = { SafeTimerClock.parseIsoEpochMs("2026-12-25T10:00:00Z")!! },
        )
        val coordinator = SafeTimerCoordinator(
            repository = repo,
            stateStore = store,
            alarmGateway = alarms,
            notifier = notifier,
            workScheduler = work,
            sessionChecker = SafeTimerSessionChecker { sessionStatus },
        )
        val controller = SafeTimerController(
            repository = repo,
            coordinator = coordinator,
            stateStore = store,
            exactAlarmChecker = { alarms.canScheduleExactAlarms() },
            optionalLocationProvider = { null },
            backgroundExecutor = Executor { it.run() },
            mainDispatcher = { it() },
            onStateChanged = {},
        )

        // 1. Start ACTIVE timer then sign out -> metadata, alarms, and notification preserved
        transport.queue.addLast {
            RestResponse(201, JSONObject().apply {
                put("server_now", "2026-12-25T10:00:00Z")
                put("timer", timerJson(id = "timer-signout-1", status = "active", expiresAt = "2026-12-25T10:15:00Z"))
            }.toString())
        }
        controller.startTimer(900)
        assertEquals(1, transport.requests.size)

        controller.clearOnSignOut(alarms, notifier)
        assertNotNull(store.getTimerState())
        assertEquals("timer-signout-1", store.getTimerState()?.timerId)
        assertEquals(SafeTimerStatus.ACTIVE, store.getTimerState()?.status)
        assertEquals(0, notifier.dismissCount)
        assertFalse(alarms.cancelled.contains("timer-signout-1"))
        assertEquals(1, transport.requests.size) // No server mutation on sign-out

        // Verify no PIN or JWT credentials are in persisted timer state
        val persistedText = store.getTimerState().toString()
        assertFalse(persistedText.contains("jwt-1"))

        // 2. Alarm fires while signed out -> no unauthenticated HTTP mutation, preserves pending action, no continuous WorkManager loop
        sessionStatus = SessionCheckStatus.UNAUTHENTICATED
        val unauthAlarm = coordinator.handleFirstDeadlineAlarm("timer-signout-1")
        assertTrue(unauthAlarm is CoordinatorOutcome.DeferredUnauthenticated)
        assertEquals(1, transport.requests.size)
        assertEquals(SafeTimerPendingAction.ENTER_EXPIRY_PENDING, store.getTimerState()?.pendingAction)
        assertEquals(0, work.enqueueCount)

        // 3. Sign back in -> reconciles active overdue timer into EXPIRY_PENDING and reschedules alarms
        sessionStatus = SessionCheckStatus.AUTHENTICATED
        transport.queue.addLast {
            RestResponse(200, JSONObject().apply {
                put("server_now", "2026-12-25T10:16:00Z")
                put("open_timer", timerJson(id = "timer-signout-1", status = "active", expiresAt = "2026-12-25T10:15:00Z"))
            }.toString())
        }
        transport.queue.addLast {
            RestResponse(200, JSONObject().apply {
                put("server_now", "2026-12-25T10:16:00Z")
                put("timer", timerJson(id = "timer-signout-1", status = "expiry_pending", expiresAt = "2026-12-25T10:15:00Z", pinWindowExpiresAt = "2026-12-25T10:16:30Z"))
            }.toString())
        }
        controller.refreshOnResumeOrSignIn()
        assertEquals(SafeTimerStatus.EXPIRY_PENDING, controller.currentState.openTimer?.status)
        assertEquals("timer-signout-1" to SafeTimerAlarmPhase.PIN_WINDOW_EXPIRY, alarms.scheduled.last())

        // 4. Sign out while EXPIRY_PENDING -> metadata, alarms, and notification STILL preserved
        controller.clearOnSignOut(alarms, notifier)
        assertEquals(SafeTimerStatus.EXPIRY_PENDING, store.getTimerState()?.status)
        assertEquals(0, notifier.dismissCount)
        assertFalse(alarms.cancelled.contains("timer-signout-1"))

        // 5. Server later cancels timer; user signs back in -> obsolete alarms cancelled and notification dismissed
        transport.queue.addLast {
            RestResponse(200, JSONObject().apply {
                put("server_now", "2026-12-25T10:17:00Z")
                put("open_timer", JSONObject.NULL)
                put("latest_timer", timerJson(id = "timer-signout-1", status = "cancelled"))
            }.toString())
        }
        controller.refreshOnResumeOrSignIn()
        assertNull(controller.currentState.openTimer)
        assertNull(store.getTimerState())
        assertTrue(alarms.cancelled.contains("timer-signout-1"))
        assertEquals(1, notifier.dismissCount)

        // 6. Sign out when NO open timer exists -> normal cleanup clears any residual state & dismisses notification
        controller.clearOnSignOut(alarms, notifier)
        assertNull(store.getTimerState())
        assertEquals(2, notifier.dismissCount)
    }
}
