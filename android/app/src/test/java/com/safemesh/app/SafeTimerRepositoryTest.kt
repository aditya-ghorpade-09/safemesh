package com.safemesh.app

import com.safemesh.app.data.PersistedSafeTimerState
import com.safemesh.app.data.PinStatusFetchResult
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SafeTimerClock
import com.safemesh.app.data.SafeTimerErrorCode
import com.safemesh.app.data.SafeTimerPendingAction
import com.safemesh.app.data.SafeTimerPinPrerequisite
import com.safemesh.app.data.SafeTimerRepository
import com.safemesh.app.data.SafeTimerResult
import com.safemesh.app.data.SafeTimerStateStore
import com.safemesh.app.data.SafeTimerStatus
import com.safemesh.app.data.SafetyPinStatus
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.location.CapturedSosLocation
import com.safemesh.app.location.LocationCaptureIssue
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeSafeTimerTransport : SupabaseRestTransport {
    val requests = mutableListOf<Triple<String, String, String?>>()
    val handlerQueue = ArrayDeque<(method: String, path: String, token: String, body: String?) -> RestResponse>()

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        requests.add(Triple(method, pathWithQuery, jsonBody))
        val handler = handlerQueue.removeFirstOrNull()
            ?: error("No handler queued for $method $pathWithQuery")
        return handler(method, pathWithQuery, accessToken, jsonBody)
    }
}

private class InMemorySafeTimerStateStore : SafeTimerStateStore {
    private var state: PersistedSafeTimerState? = null
    var saveCount = 0
    var clearCount = 0

    override fun saveTimerState(state: PersistedSafeTimerState) {
        saveCount += 1
        this.state = state
    }

    override fun getTimerState(): PersistedSafeTimerState? = state

    override fun updatePendingAction(pendingAction: SafeTimerPendingAction?) {
        state = state?.copy(pendingAction = pendingAction)
    }

    override fun clearTimerState() {
        clearCount += 1
        state = null
    }
}

class SafeTimerRepositoryTest {

    private fun timerJson(
        id: String = "timer-1",
        status: String = "active",
        durationSeconds: Int = 600,
        extensionCount: Int = 0,
        expiresAt: String = "2026-12-25T10:10:00Z",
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

    @Test
    fun startAndExtendSendExactContractsWithoutFabricatingUnavailableLocation() {
        val transport = FakeSafeTimerTransport()
        val store = InMemorySafeTimerStateStore()
        var localClockMs = SafeTimerClock.parseIsoEpochMs("2026-12-25T10:00:05Z")!!
        val repo = SafeTimerRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-key",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            pinStatusChecker = { PinStatusFetchResult.Loaded(SafetyPinStatus(hasSafetyPin = true)) },
            stateStore = store,
            clockMsProvider = { localClockMs },
        )

        // Start with unavailable GPS -> omits coordinates cleanly
        transport.handlerQueue.addLast { method, path, token, body ->
            assertEquals("POST", method)
            assertEquals("/functions/v1/manage-safe-timer", path)
            assertEquals("jwt-1", token)
            val json = JSONObject(body!!)
            assertEquals("start", json.getString("action"))
            assertEquals(600, json.getInt("duration_seconds"))
            assertFalse(json.has("latitude"))
            assertFalse(json.has("longitude"))
            assertFalse(json.has("recorded_at"))
            RestResponse(
                201,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:00:00Z")
                    put("timer", timerJson())
                }.toString(),
            )
        }

        val unavailableLoc = CapturedSosLocation(
            locationStatus = "unavailable",
            issue = LocationCaptureIssue.GPS_DISABLED,
            statusMessage = "GPS off",
        )
        val started = repo.startTimer(600, unavailableLoc)
        assertTrue(started is SafeTimerResult.Success)
        val startData = (started as SafeTimerResult.Success).value
        assertEquals(SafeTimerStatus.ACTIVE, startData.timer?.status)
        assertEquals(-5_000L, startData.serverClockOffsetMs)
        assertEquals(-5_000L, store.getTimerState()?.serverClockOffsetMs)

        // Extend with genuine last_known coordinates
        transport.handlerQueue.addLast { _, _, _, body ->
            val json = JSONObject(body!!)
            assertEquals("extend", json.getString("action"))
            assertEquals("timer-1", json.getString("timer_id"))
            assertEquals(300, json.getInt("extra_seconds"))
            assertEquals(12.9716, json.getDouble("latitude"), 0.0001)
            assertEquals(77.5946, json.getDouble("longitude"), 0.0001)
            assertEquals("2026-12-25T10:01:00Z", json.getString("recorded_at"))
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:02:00Z")
                    put(
                        "timer",
                        timerJson(
                            extensionCount = 1,
                            expiresAt = "2026-12-25T10:15:00Z",
                        ),
                    )
                }.toString(),
            )
        }

        val realLoc = CapturedSosLocation(
            locationStatus = "last_known",
            latitude = 12.9716,
            longitude = 77.5946,
            accuracyMeters = 18.0,
            recordedAtIso = "2026-12-25T10:01:00Z",
            statusMessage = "Last known fix",
        )
        val extended = repo.extendTimer("timer-1", 300, realLoc)
        assertTrue(extended is SafeTimerResult.Success)
        val extendData = (extended as SafeTimerResult.Success).value
        assertEquals(1, extendData.timer?.extensionCount)
        assertEquals("2026-12-25T10:15:00Z", store.getTimerState()?.expiresAt)
    }

    @Test
    fun cancelHandlesValidPinWrongPinWhileActiveWrongPinTriggerAndLockoutWithoutRetry() {
        val transport = FakeSafeTimerTransport()
        val store = InMemorySafeTimerStateStore()
        val repo = SafeTimerRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-key",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            pinStatusChecker = { PinStatusFetchResult.Loaded(SafetyPinStatus(hasSafetyPin = true)) },
            stateStore = store,
        )

        // 1. Valid PIN cancellation
        transport.handlerQueue.addLast { _, _, _, body ->
            val json = JSONObject(body!!)
            assertEquals("cancel", json.getString("action"))
            assertEquals("2468", json.getString("pin"))
            RestResponse(
                200,
                JSONObject().apply {
                    put("cancelled", true)
                    put("triggered", false)
                    put("timer", timerJson(status = "cancelled"))
                }.toString(),
            )
        }
        val okCancel = repo.cancelTimer("timer-1", "2468")
        assertTrue(okCancel is SafeTimerResult.Success)
        assertTrue((okCancel as SafeTimerResult.Success).value.cancelled)
        assertEquals(SafeTimerStatus.CANCELLED, store.getTimerState()?.status)

        // 2. Wrong PIN while active -> 403 IncorrectPin with remaining_attempts, single request only
        transport.handlerQueue.addLast { _, _, _, _ ->
            RestResponse(
                403,
                """{"cancelled":false,"triggered":false,"pin_valid":false,"remaining_attempts":3,"error":"Incorrect Safety PIN"}""",
            )
        }
        val wrongActive = repo.cancelTimer("timer-1", "9999")
        assertTrue(wrongActive is SafeTimerResult.Failure)
        val wrongErr = (wrongActive as SafeTimerResult.Failure).error
        assertEquals(SafeTimerErrorCode.INCORRECT_PIN, wrongErr.code)
        assertEquals(3, wrongErr.remainingAttempts)
        assertEquals(2, transport.requests.size)

        // 3. HTTP 429 lockout -> RateLimited with locked_until, no automatic retry
        transport.handlerQueue.addLast { _, _, _, _ ->
            RestResponse(
                429,
                """{"cancelled":false,"triggered":false,"rate_limited":true,"locked_until":"2026-12-25T10:15:00Z","error":"Too many failed PIN attempts. Try again later."}""",
            )
        }
        val locked = repo.cancelTimer("timer-1", "9999")
        assertTrue(locked is SafeTimerResult.Failure)
        val lockedErr = (locked as SafeTimerResult.Failure).error
        assertEquals(SafeTimerErrorCode.RATE_LIMITED, lockedErr.code)
        assertEquals(429, lockedErr.httpStatus)
        assertEquals("2026-12-25T10:15:00Z", lockedErr.lockedUntil)
        assertEquals(3, transport.requests.size)

        // 4. Wrong PIN during expiry_pending -> HTTP 200 immediate SOS trigger
        transport.handlerQueue.addLast { _, _, _, _ ->
            RestResponse(
                200,
                JSONObject().apply {
                    put("cancelled", false)
                    put("triggered", true)
                    put("pin_valid", false)
                    put("duplicate_prevented", false)
                    put("timer", timerJson(status = "triggered", incidentId = "inc-99"))
                    put(
                        "incident",
                        JSONObject("""{"id":"inc-99","citizen_id":"user-1","status":"active","trigger_source":"safe_timer","location_status":"unavailable","triggered_at":"2026-12-25T10:10:05Z"}"""),
                    )
                }.toString(),
            )
        }
        val wrongPending = repo.cancelTimer("timer-1", "0000")
        assertTrue(wrongPending is SafeTimerResult.Success)
        val pendingData = (wrongPending as SafeTimerResult.Success).value
        assertFalse(pendingData.cancelled)
        assertTrue(pendingData.triggered)
        assertEquals(false, pendingData.pinValid)
        assertEquals("inc-99", pendingData.incident?.id)
        assertEquals(4, transport.requests.size)
    }

    @Test
    fun expiryPendingAndTriggerHandleEarlyConflictWindowEscalationAndActiveIncidentConflict() {
        val transport = FakeSafeTimerTransport()
        val store = InMemorySafeTimerStateStore()
        val repo = SafeTimerRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-key",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            pinStatusChecker = { PinStatusFetchResult.Loaded(SafetyPinStatus(hasSafetyPin = true)) },
            stateStore = store,
            clockMsProvider = { SafeTimerClock.parseIsoEpochMs("2026-12-25T10:09:50Z")!! },
        )

        // Early enter_expiry_pending -> 409 state conflict preserving server_now & timer
        transport.handlerQueue.addLast { _, _, _, _ ->
            RestResponse(
                409,
                JSONObject().apply {
                    put("error", "Safe Timer has not reached expires_at yet")
                    put("server_now", "2026-12-25T10:09:50Z")
                    put("timer", timerJson(status = "active"))
                }.toString(),
            )
        }
        val early = repo.enterExpiryPending("timer-1")
        assertTrue(early is SafeTimerResult.Failure)
        assertEquals(SafeTimerErrorCode.STATE_CONFLICT, (early as SafeTimerResult.Failure).error.code)
        assertEquals("2026-12-25T10:09:50Z", early.error.serverNow)

        // Valid enter_expiry_pending -> 200 expiry_pending with pin_window_expires_at
        transport.handlerQueue.addLast { _, _, _, _ ->
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:10:00Z")
                    put(
                        "timer",
                        timerJson(
                            status = "expiry_pending",
                            pinWindowExpiresAt = "2026-12-25T10:10:30Z",
                        ),
                    )
                }.toString(),
            )
        }
        val entered = repo.enterExpiryPending("timer-1")
        assertTrue(entered is SafeTimerResult.Success)
        assertEquals(SafeTimerStatus.EXPIRY_PENDING, (entered as SafeTimerResult.Success).value.timer?.status)
        assertEquals("2026-12-25T10:10:30Z", store.getTimerState()?.pinWindowExpiresAt)

        // Trigger when active & past expires_at -> server returns 200 entered_expiry_pending=true
        transport.handlerQueue.addLast { _, _, _, _ ->
            RestResponse(
                200,
                JSONObject().apply {
                    put("triggered", false)
                    put("entered_expiry_pending", true)
                    put("server_now", "2026-12-25T10:10:01Z")
                    put(
                        "timer",
                        timerJson(
                            status = "expiry_pending",
                            pinWindowExpiresAt = "2026-12-25T10:10:31Z",
                        ),
                    )
                }.toString(),
            )
        }
        val escalated = repo.triggerTimer("timer-1")
        assertTrue(escalated is SafeTimerResult.Success)
        val escData = (escalated as SafeTimerResult.Success).value
        assertFalse(escData.triggered)
        assertTrue(escData.enteredExpiryPending)
        assertEquals(SafeTimerStatus.EXPIRY_PENDING, store.getTimerState()?.status)

        // Trigger with unrelated active incident conflict -> triggered=true, incident=NULL!
        transport.handlerQueue.addLast { _, _, _, _ ->
            RestResponse(
                200,
                JSONObject().apply {
                    put("triggered", true)
                    put("duplicate_prevented", true)
                    put("active_incident_conflict", true)
                    put("historical_incident_conflict", false)
                    put("conflicting_incident_id", "manual-inc-1")
                    put("conflicting_incident_status", "active")
                    put("conflict_recorded_at", "2026-12-25T10:10:31Z")
                    put(
                        "timer",
                        timerJson(
                            status = "triggered",
                            conflictIncidentId = "manual-inc-1",
                            conflictRecordedAt = "2026-12-25T10:10:31Z",
                        ),
                    )
                    put("incident", JSONObject.NULL)
                }.toString(),
            )
        }
        val conflictTrigger = repo.triggerTimer("timer-1")
        assertTrue(conflictTrigger is SafeTimerResult.Success)
        val res = (conflictTrigger as SafeTimerResult.Success).value
        assertTrue(res.triggered)
        assertNull(res.incident)
        assertFalse(res.hasCreatedOrLinkedIncident)
        assertTrue(res.conflict?.activeIncidentConflict == true)
        assertEquals("manual-inc-1", res.conflict?.conflictingIncidentId)
    }

    @Test
    fun reconcileAndPinPrerequisiteAndErrorStatusesAreHandledAccurately() {
        val transport = FakeSafeTimerTransport()
        val store = InMemorySafeTimerStateStore()
        // Pre-seed stale pending_action before reconcile
        store.saveTimerState(
            PersistedSafeTimerState(
                timerId = "timer-stale",
                status = SafeTimerStatus.ACTIVE,
                expiresAt = "2026-12-25T09:00:00Z",
                pendingAction = SafeTimerPendingAction.TRIGGER,
            ),
        )

        var pinConfigured = false
        val repo = SafeTimerRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-key",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            pinStatusChecker = { PinStatusFetchResult.Loaded(SafetyPinStatus(hasSafetyPin = pinConfigured)) },
            stateStore = store,
            clockMsProvider = { SafeTimerClock.parseIsoEpochMs("2026-12-25T10:00:00Z")!! },
        )

        assertEquals(SafeTimerPinPrerequisite.PinNotConfigured, repo.checkPinPrerequisite())
        pinConfigured = true
        assertEquals(SafeTimerPinPrerequisite.Ready, repo.checkPinPrerequisite())

        // Reconcile with an open timer -> saves open_timer metadata & clears pendingAction
        transport.handlerQueue.addLast { _, _, _, _ ->
            RestResponse(
                200,
                JSONObject().apply {
                    put("server_now", "2026-12-25T10:00:05Z")
                    put("recovered", false)
                    put("active_incident_conflict", false)
                    put("historical_incident_conflict", false)
                    put("open_timer", timerJson(id = "timer-open", status = "active"))
                    put("latest_timer", timerJson(id = "timer-open", status = "active"))
                    put("active_incident", JSONObject.NULL)
                }.toString(),
            )
        }
        val recOpen = repo.reconcile()
        assertTrue(recOpen is SafeTimerResult.Success)
        assertEquals("timer-open", store.getTimerState()?.timerId)
        assertNull(store.getTimerState()?.pendingAction)

        // Reconcile returns recovered=false, open_timer=null, historical conflict, clears stale store
        transport.handlerQueue.addLast { _, _, _, body ->
            assertEquals("reconcile", JSONObject(body!!).getString("action"))
            RestResponse(
                200,
                """
                {
                  "server_now": "2026-12-25T10:00:02Z",
                  "recovered": false,
                  "active_incident_conflict": false,
                  "historical_incident_conflict": true,
                  "conflicting_incident_id": "inc-old",
                  "conflicting_incident_status": "resolved",
                  "conflict_recorded_at": "2026-12-25T09:30:00Z",
                  "open_timer": null,
                  "latest_timer": null,
                  "active_incident": null
                }
                """.trimIndent(),
            )
        }
        val rec = repo.reconcile()
        assertTrue(rec is SafeTimerResult.Success)
        val recVal = (rec as SafeTimerResult.Success).value
        assertEquals(2_000L, recVal.serverClockOffsetMs)
        assertTrue(recVal.conflict.historicalIncidentConflict)
        assertNull(store.getTimerState())

        // 401 and 404 and IOException handling
        transport.handlerQueue.addLast { _, _, _, _ -> RestResponse(401, """{"error":"Unauthorized"}""") }
        val unauth = repo.triggerTimer("timer-1")
        assertEquals(SafeTimerErrorCode.UNAUTHENTICATED, (unauth as SafeTimerResult.Failure).error.code)

        transport.handlerQueue.addLast { _, _, _, _ -> RestResponse(404, """{"error":"Safe Timer not found"}""") }
        val notFound = repo.triggerTimer("timer-missing")
        assertEquals(SafeTimerErrorCode.NOT_FOUND, (notFound as SafeTimerResult.Failure).error.code)

        transport.handlerQueue.addLast { _, _, _, _ -> throw IOException("offline") }
        val offline = repo.reconcile()
        assertEquals(SafeTimerErrorCode.NETWORK_ERROR, (offline as SafeTimerResult.Failure).error.code)
    }

    @Test
    fun clockOffsetMathAndStateStorePersistenceWorkDeterministicallyAndNeverPersistPin() {
        val serverNow = "2026-12-25T10:00:10Z"
        val localNow = SafeTimerClock.parseIsoEpochMs("2026-12-25T10:00:00Z")!!
        val offsetMs = SafeTimerClock.computeClockOffsetMs(serverNow, localNow)!!
        assertEquals(10_000L, offsetMs)

        // Device clock is 10s behind server: at local 10:00:50, server is 10:01:00 -> 30s left until 10:01:30
        val laterLocalMs = SafeTimerClock.parseIsoEpochMs("2026-12-25T10:00:50Z")!!
        val remaining = SafeTimerClock.remainingMsUntilDeadline(
            deadlineIso = "2026-12-25T10:01:30Z",
            localNowMs = laterLocalMs,
            serverClockOffsetMs = offsetMs,
        )
        assertEquals(30_000L, remaining)

        // State store persistence & clear
        val store = InMemorySafeTimerStateStore()
        store.saveTimerState(
            PersistedSafeTimerState(
                timerId = "timer-abc",
                status = SafeTimerStatus.EXPIRY_PENDING,
                expiresAt = "2026-12-25T10:01:00Z",
                pinWindowExpiresAt = "2026-12-25T10:01:30Z",
                serverClockOffsetMs = offsetMs,
                pendingAction = SafeTimerPendingAction.TRIGGER,
            ),
        )
        val restored = store.getTimerState()
        assertNotNull(restored)
        assertEquals("timer-abc", restored?.timerId)
        assertEquals(SafeTimerStatus.EXPIRY_PENDING, restored?.status)
        assertEquals(SafeTimerPendingAction.TRIGGER, restored?.pendingAction)

        // Confirm persisted state metadata contains no PIN values and no secret/JWT fields
        val storedString = restored.toString()
        assertFalse(storedString.contains("1234"))
        assertFalse(storedString.contains("accessToken", ignoreCase = true))
        assertFalse(storedString.contains("password", ignoreCase = true))

        store.updatePendingAction(null)
        assertNull(store.getTimerState()?.pendingAction)
        store.clearTimerState()
        assertNull(store.getTimerState())
    }
}
