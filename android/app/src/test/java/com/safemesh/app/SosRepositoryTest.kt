package com.safemesh.app

import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SosCancelResult
import com.safemesh.app.data.SosDispatchResult
import com.safemesh.app.data.SosHoldActivationRules
import com.safemesh.app.data.SosIncident
import com.safemesh.app.data.SosRepository
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.location.CapturedSosLocation
import com.safemesh.app.location.LocationCaptureIssue
import com.safemesh.app.location.LocationFixSample
import com.safemesh.app.location.SosLocationClassifier
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeSosTransport : SupabaseRestTransport {
    val requests = mutableListOf<Triple<String, String, String?>>()
    var handler: (method: String, path: String, token: String, body: String?) -> RestResponse =
        { _, _, _, _ -> RestResponse(200, "{}") }

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        requests.add(Triple(method, pathWithQuery, jsonBody))
        return handler(method, pathWithQuery, accessToken, jsonBody)
    }
}

class SosRepositoryTest {

    @Test
    fun holdActivationRequiresFull1500msAndCancelsOnEarlyRelease() {
        assertEquals(1_500L, SosHoldActivationRules.REQUIRED_HOLD_DURATION_MS)
        // Simple tap / early release before 1.5s never activates SOS
        assertFalse(SosHoldActivationRules.isHoldCompleted(0L))
        assertFalse(SosHoldActivationRules.isHoldCompleted(120L))
        assertFalse(SosHoldActivationRules.isHoldCompleted(1_499L))
        assertEquals(0.5f, SosHoldActivationRules.progressFraction(750L), 0.001f)

        // Full 1.5s hold activates confirmation flow
        assertTrue(SosHoldActivationRules.isHoldCompleted(1_500L))
        assertTrue(SosHoldActivationRules.isHoldCompleted(1_800L))
        assertEquals(1.0f, SosHoldActivationRules.progressFraction(2_000L), 0.001f)
    }

    @Test
    fun dispatchSuccessSendsExpectedContractWithLiveGpsAndUnavailableLocation() {
        val transport = FakeSosTransport()
        transport.handler = { method, path, token, body ->
            assertEquals("POST", method)
            assertEquals("/functions/v1/dispatch-sos", path)
            assertEquals("jwt-citizen-1", token)
            val json = JSONObject(body!!)
            assertEquals("trigger", json.getString("action"))
            assertEquals("manual_sos", json.getString("trigger_source"))

            if (json.getString("location_status") == "live_gps") {
                assertEquals(37.7749, json.getDouble("latitude"), 0.0001)
                assertEquals(-122.4194, json.getDouble("longitude"), 0.0001)
                RestResponse(
                    201,
                    """{"created":true,"duplicate_prevented":false,"incident":{"id":"inc-1","citizen_id":"u-1","status":"active","trigger_source":"manual_sos","location_status":"live_gps","triggered_at":"2026-12-25T08:00:00Z"},"notified_guardian_count":2,"queued_push_count":2,"partial_failure":false,"warnings":[]}""",
                )
            } else {
                assertFalse(json.has("latitude"))
                assertFalse(json.has("longitude"))
                RestResponse(
                    201,
                    """{"created":true,"duplicate_prevented":false,"incident":{"id":"inc-2","citizen_id":"u-1","status":"active","trigger_source":"manual_sos","location_status":"unavailable","triggered_at":"2026-12-25T08:00:00Z"},"notified_guardian_count":0,"queued_push_count":0,"partial_failure":false,"warnings":[]}""",
                )
            }
        }

        val repo = SosRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = transport,
            accessTokenProvider = { "jwt-citizen-1" },
            userIdProvider = { "u-1" },
        )

        val liveRes = repo.dispatchManualSos(
            CapturedSosLocation(
                locationStatus = "live_gps",
                latitude = 37.7749,
                longitude = -122.4194,
                accuracyMeters = 6.0,
                recordedAtIso = "2026-12-25T08:00:00Z",
                statusMessage = "Live GPS coordinates captured.",
            ),
        )
        assertTrue(liveRes is SosDispatchResult.Active)
        val liveActive = liveRes as SosDispatchResult.Active
        assertEquals("inc-1", liveActive.incident.id)
        assertTrue(liveActive.created)
        assertEquals(2, liveActive.notifiedGuardianCount)

        val deniedRes = repo.dispatchManualSos(
            CapturedSosLocation(
                locationStatus = "unavailable",
                issue = LocationCaptureIssue.PERMISSION_DENIED,
                statusMessage = "Location permission denied; dispatching SOS without coordinates.",
            ),
        )
        assertTrue(deniedRes is SosDispatchResult.Active)
        assertEquals("unavailable", (deniedRes as SosDispatchResult.Active).incident.locationStatus)
    }

    @Test
    fun duplicatePreventionSkipsSecondDispatchAndFetchesExistingActiveIncident() {
        val transport = FakeSosTransport()
        val existingIncident = SosIncident(
            id = "inc-existing",
            citizenId = "u-1",
            status = "active",
            triggerSource = "manual_sos",
            locationStatus = "live_gps",
            triggeredAt = "2026-12-25T08:00:00Z",
        )

        transport.handler = { method, path, _, _ ->
            if (method == "GET" && path.startsWith("/rest/v1/incidents")) {
                RestResponse(
                    200,
                    """[{"id":"inc-existing","citizen_id":"u-1","status":"active","trigger_source":"manual_sos","location_status":"live_gps","triggered_at":"2026-12-25T08:00:00Z"}]""",
                )
            } else {
                RestResponse(500, "unexpected POST")
            }
        }

        val repo = SosRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = transport,
            accessTokenProvider = { "jwt-citizen-1" },
            userIdProvider = { "u-1" },
        )

        val fetched = repo.fetchActiveIncident()
        assertNotNull(fetched)
        assertEquals("inc-existing", fetched!!.id)

        val duplicateAttempt = repo.dispatchManualSos(
            CapturedSosLocation(locationStatus = "unavailable", statusMessage = "Unavailable"),
            knownActiveIncident = existingIncident,
        )
        assertTrue(duplicateAttempt is SosDispatchResult.Active)
        assertTrue((duplicateAttempt as SosDispatchResult.Active).duplicatePrevented)
        assertFalse(duplicateAttempt.created)
        // Only the GET lookup happened; no duplicate dispatch POST was sent
        assertFalse(transport.requests.any { it.first == "POST" })
    }

    @Test
    fun dispatchFailureHandlesNetworkExceptionAndBackendRejectionSafely() {
        val failingTransport = FakeSosTransport().apply {
            handler = { _, _, _, _ -> throw IOException("Network unreachable") }
        }
        val repo1 = SosRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = failingTransport,
            accessTokenProvider = { "jwt-citizen-1" },
            userIdProvider = { "u-1" },
        )
        val netErr = repo1.dispatchManualSos(
            CapturedSosLocation(locationStatus = "unavailable", statusMessage = "Unavailable"),
        )
        assertTrue(netErr is SosDispatchResult.Failed)

        val rejectedTransport = FakeSosTransport().apply {
            handler = { _, _, _, _ -> RestResponse(401, """{"error":"Unauthorized"}""") }
        }
        val repo2 = SosRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = rejectedTransport,
            accessTokenProvider = { "expired-jwt" },
            userIdProvider = { "u-1" },
        )
        val authErr = repo2.dispatchManualSos(
            CapturedSosLocation(locationStatus = "unavailable", statusMessage = "Unavailable"),
        )
        assertTrue(authErr is SosDispatchResult.Failed)
        assertEquals("Unauthorized", (authErr as SosDispatchResult.Failed).message)

        // Missing auth token fails cleanly before network
        val unauthRepo = SosRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = rejectedTransport,
            accessTokenProvider = { null },
            userIdProvider = { null },
        )
        val noJwt = unauthRepo.dispatchManualSos(
            CapturedSosLocation(locationStatus = "unavailable", statusMessage = "Unavailable"),
        )
        assertTrue(noJwt is SosDispatchResult.Failed)
    }

    @Test
    fun cancelActiveSosUsesServerSidePinVerificationAndHandlesErrors() {
        val transport = FakeSosTransport()
        val repo = SosRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = transport,
            accessTokenProvider = { "jwt-citizen-1" },
            userIdProvider = { "u-1" },
        )

        // Invalid PIN format rejected locally before network
        val invalidFmt = repo.cancelActiveSos("inc-1", "12")
        assertTrue(invalidFmt is SosCancelResult.Failed)
        assertTrue(transport.requests.isEmpty())

        // Server reports PIN not configured
        transport.handler = { _, _, _, _ -> RestResponse(400, """{"error":"Safety PIN is not configured"}""") }
        assertTrue(repo.cancelActiveSos("inc-1", "1234") is SosCancelResult.PinNotConfigured)

        // Incorrect PIN reports remaining attempts
        transport.handler = { _, _, _, _ ->
            RestResponse(403, """{"error":"Incorrect Safety PIN","remaining_attempts":3}""")
        }
        val wrong = repo.cancelActiveSos("inc-1", "9999")
        assertTrue(wrong is SosCancelResult.IncorrectPin)
        assertEquals(3, (wrong as SosCancelResult.IncorrectPin).remainingAttempts)

        // Rate limited
        transport.handler = { _, _, _, _ ->
            RestResponse(429, """{"error":"Too many failed PIN attempts. Try again later.","rate_limited":true}""")
        }
        assertTrue(repo.cancelActiveSos("inc-1", "9999") is SosCancelResult.RateLimited)

        // Valid server PIN cancels SOS
        transport.handler = { _, path, _, body ->
            assertEquals("/functions/v1/dispatch-sos", path)
            val json = JSONObject(body!!)
            assertEquals("cancel", json.getString("action"))
            assertEquals("inc-1", json.getString("incident_id"))
            assertEquals("4321", json.getString("pin"))
            RestResponse(
                200,
                """{"cancelled":true,"incident":{"id":"inc-1","citizen_id":"u-1","status":"cancelled","trigger_source":"manual_sos","location_status":"live_gps","triggered_at":"2026-12-25T08:00:00Z"}}""",
            )
        }
        val cancelled = repo.cancelActiveSos("inc-1", "4321")
        assertTrue(cancelled is SosCancelResult.Cancelled)
        assertEquals("cancelled", (cancelled as SosCancelResult.Cancelled).incident.status)
    }

    @Test
    fun locationClassifierDistinguishesFreshGpsStaleLastKnownAndUnavailable() {
        val nowMs = 1_700_000_000_000L

        // 1. Fresh fix (10s old) -> live_gps
        val freshSample = LocationFixSample(
            latitude = 37.7749,
            longitude = -122.4194,
            accuracyMeters = 5.0,
            recordedAtEpochMs = nowMs - 10_000L,
            isMock = false,
        )
        val freshResult = SosLocationClassifier.classify(freshSample, null, nowMs)
        assertEquals("live_gps", freshResult.locationStatus)
        assertEquals("2023-11-14T22:13:10Z", freshResult.recordedAtIso)

        // 2. Stale fix from fresh-request API (3 minutes old) -> MUST NOT be labelled live_gps
        val staleFreshAttempt = LocationFixSample(
            latitude = 37.7749,
            longitude = -122.4194,
            accuracyMeters = 12.0,
            recordedAtEpochMs = nowMs - 180_000L,
            isMock = false,
        )
        val downgraded = SosLocationClassifier.classify(staleFreshAttempt, null, nowMs)
        assertEquals("last_known", downgraded.locationStatus)
        assertEquals("2023-11-14T22:10:20Z", downgraded.recordedAtIso)

        // 3. Timed-out fresh attempt + valid lastKnown fallback -> last_known with authentic timestamp
        val fallback = LocationFixSample(
            latitude = 37.7750,
            longitude = -122.4190,
            accuracyMeters = 20.0,
            recordedAtEpochMs = nowMs - 600_000L,
            isMock = false,
        )
        val fallbackResult = SosLocationClassifier.classify(null, fallback, nowMs)
        assertEquals("last_known", fallbackResult.locationStatus)
        assertEquals("2023-11-14T22:03:20Z", fallbackResult.recordedAtIso)

        // 4. Mock fix & zero-timestamp fix rejected -> unavailable with null coordinates & timestamp
        val mockFix = freshSample.copy(isMock = true)
        val zeroTimeFix = fallback.copy(recordedAtEpochMs = 0L)
        val unavailableResult = SosLocationClassifier.classify(mockFix, zeroTimeFix, nowMs)
        assertEquals("unavailable", unavailableResult.locationStatus)
        assertNull(unavailableResult.latitude)
        assertNull(unavailableResult.longitude)
        assertNull(unavailableResult.recordedAtIso)
    }

    @Test
    fun repositoryDispatchesAccurateLastKnownTimestampAndRejectsUnstampedLastKnown() {
        val transport = FakeSosTransport()
        val capturedBodies = mutableListOf<JSONObject>()
        transport.handler = { _, _, _, body ->
            val json = JSONObject(body!!)
            capturedBodies.add(json)
            val status = json.getString("location_status")
            RestResponse(
                201,
                """{"created":true,"duplicate_prevented":false,"incident":{"id":"inc-x","citizen_id":"u-1","status":"active","trigger_source":"manual_sos","location_status":"$status","triggered_at":"2026-12-25T08:00:00Z"},"notified_guardian_count":0,"queued_push_count":0,"partial_failure":false,"warnings":[]}""",
            )
        }

        val repo = SosRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = transport,
            accessTokenProvider = { "jwt-citizen-1" },
            userIdProvider = { "u-1" },
        )

        // Valid last_known sends location_status="last_known" + original recorded_at
        repo.dispatchManualSos(
            CapturedSosLocation(
                locationStatus = "last_known",
                latitude = 37.775,
                longitude = -122.419,
                accuracyMeters = 18.0,
                recordedAtIso = "2026-12-25T07:40:00Z",
                statusMessage = "Using last known location.",
            ),
        )
        assertEquals("last_known", capturedBodies[0].getString("location_status"))
        assertEquals("2026-12-25T07:40:00Z", capturedBodies[0].getString("recorded_at"))

        // Unstamped last_known without recordedAtIso must downgrade to unavailable (no coords sent)
        repo.dispatchManualSos(
            CapturedSosLocation(
                locationStatus = "last_known",
                latitude = 37.775,
                longitude = -122.419,
                recordedAtIso = null,
                statusMessage = "Missing timestamp",
            ),
        )
        assertEquals("unavailable", capturedBodies[1].getString("location_status"))
        assertFalse(capturedBodies[1].has("latitude"))
        assertFalse(capturedBodies[1].has("longitude"))
        assertFalse(capturedBodies[1].has("recorded_at"))
    }
}
