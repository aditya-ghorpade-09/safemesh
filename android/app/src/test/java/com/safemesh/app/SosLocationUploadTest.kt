package com.safemesh.app

import com.safemesh.app.data.LocationUploadResult
import com.safemesh.app.data.LocationUploadSample
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SosRepository
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.fcm.SafeMeshNotificationManager
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class RecordingUploadTransport : SupabaseRestTransport {
    data class RecordedCall(
        val method: String,
        val pathWithQuery: String,
        val accessToken: String,
        val jsonBody: String?,
        val extraHeaders: Map<String, String>,
    )

    val calls = mutableListOf<RecordedCall>()
    var handler: (RecordedCall) -> RestResponse = { RestResponse(201, "") }

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        val call = RecordedCall(method, pathWithQuery, accessToken, jsonBody, extraHeaders)
        calls.add(call)
        return handler(call)
    }
}

class SosLocationUploadTest {

    private fun makeRepo(
        transport: RecordingUploadTransport,
        token: String? = "jwt-citizen-1",
        userId: String? = "user-auth-123",
        nowMs: Long = 1_700_000_000_000L,
    ): SosRepository = SosRepository(
        supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
        supabaseAnonKey = "anon-key-placeholder",
        transport = transport,
        accessTokenProvider = { token },
        userIdProvider = { userId },
        nowMsProvider = { nowMs },
    )

    @Test
    fun uploadFreshLiveGpsSendsExpectedEndpointHeadersAndSanitizedPayload() {
        val nowMs = 1_700_000_000_000L
        val transport = RecordingUploadTransport()
        val repo = makeRepo(transport, nowMs = nowMs)

        val res = repo.uploadLocationUpdate(
            LocationUploadSample(
                incidentId = "inc-123",
                latitude = 12.9716,
                longitude = 77.5946,
                accuracyMeters = 5.5,
                recordedAtEpochMs = nowMs - 10_000L,
                isMock = false,
                speedMps = 1.8,
                headingDegrees = 180.0,
                batteryLevel = 84,
            ),
        )

        assertTrue(res is LocationUploadResult.Uploaded)
        val uploaded = res as LocationUploadResult.Uploaded
        assertEquals("live_gps", uploaded.locationSource)
        assertEquals("2023-11-14T22:13:10Z", uploaded.recordedAtIso)

        assertEquals(1, transport.calls.size)
        val call = transport.calls[0]
        assertEquals("POST", call.method)
        assertEquals("/rest/v1/location_updates", call.pathWithQuery)
        assertEquals("jwt-citizen-1", call.accessToken)
        assertEquals("return=minimal", call.extraHeaders["Prefer"])

        val json = JSONObject(call.jsonBody!!)
        assertEquals("inc-123", json.getString("incident_id"))
        assertEquals("user-auth-123", json.getString("citizen_id"))
        assertEquals("live_gps", json.getString("location_source"))
        assertEquals(12.9716, json.getDouble("latitude"), 0.0001)
        assertEquals(77.5946, json.getDouble("longitude"), 0.0001)
        assertEquals(5.5, json.getDouble("accuracy_meters"), 0.01)
        assertEquals(1.8, json.getDouble("speed_mps"), 0.01)
        assertEquals(180.0, json.getDouble("heading_degrees"), 0.01)
        assertEquals(84, json.getInt("battery_level"))
        assertEquals("2023-11-14T22:13:10Z", json.getString("recorded_at"))

        // Never send server-controlled or credential fields
        assertFalse(json.has("is_initial"))
        assertFalse(json.has("created_at"))
        assertFalse(json.has("pin"))
        assertFalse(json.has("safety_pin_hash"))
    }

    @Test
    fun uploadOlderValidSampleClassifiesAsLastKnown() {
        val nowMs = 1_700_000_000_000L
        val transport = RecordingUploadTransport()
        val repo = makeRepo(transport, nowMs = nowMs)

        val res = repo.uploadLocationUpdate(
            LocationUploadSample(
                incidentId = "inc-123",
                latitude = 12.9720,
                longitude = 77.5950,
                accuracyMeters = null,
                recordedAtEpochMs = nowMs - 180_000L, // 3 minutes old -> last_known
                isMock = false,
            ),
        )

        assertTrue(res is LocationUploadResult.Uploaded)
        assertEquals("last_known", (res as LocationUploadResult.Uploaded).locationSource)
        val json = JSONObject(transport.calls[0].jsonBody!!)
        assertEquals("last_known", json.getString("location_source"))
        assertFalse(json.has("accuracy_meters"))
        assertFalse(json.has("is_initial"))
        assertFalse(json.has("created_at"))
    }

    @Test
    fun invalidAndMockSamplesRejectedBeforeNetworkCall() {
        val nowMs = 1_700_000_000_000L
        val transport = RecordingUploadTransport()
        val repo = makeRepo(transport, nowMs = nowMs)

        val invalidSamples = listOf(
            // Mock fix
            LocationUploadSample("inc-1", 12.97, 77.59, 5.0, nowMs - 1_000L, isMock = true),
            // Non-finite coordinate
            LocationUploadSample("inc-1", Double.NaN, 77.59, 5.0, nowMs - 1_000L),
            // Out-of-range latitude
            LocationUploadSample("inc-1", 91.0, 77.59, 5.0, nowMs - 1_000L),
            // Out-of-range longitude
            LocationUploadSample("inc-1", 12.97, -181.0, 5.0, nowMs - 1_000L),
            // Negative accuracy
            LocationUploadSample("inc-1", 12.97, 77.59, -2.0, nowMs - 1_000L),
            // Future timestamp beyond skew
            LocationUploadSample("inc-1", 12.97, 77.59, 5.0, nowMs + 45_000L),
            // Blank incident ID
            LocationUploadSample("   ", 12.97, 77.59, 5.0, nowMs - 1_000L),
        )

        for (sample in invalidSamples) {
            val res = repo.uploadLocationUpdate(sample)
            assertTrue("Expected InvalidSample for $sample", res is LocationUploadResult.InvalidSample)
        }
        assertTrue("No network request should occur for invalid samples", transport.calls.isEmpty())
    }

    @Test
    fun missingSessionHandledSafelyWithoutNetworkCall() {
        val nowMs = 1_700_000_000_000L
        val transport = RecordingUploadTransport()
        val sample = LocationUploadSample("inc-1", 12.97, 77.59, 5.0, nowMs - 1_000L)

        val noTokenRepo = makeRepo(transport, token = null, nowMs = nowMs)
        assertTrue(noTokenRepo.uploadLocationUpdate(sample) is LocationUploadResult.Unauthenticated)

        val noUserRepo = makeRepo(transport, userId = "", nowMs = nowMs)
        assertTrue(noUserRepo.uploadLocationUpdate(sample) is LocationUploadResult.Unauthenticated)
        assertTrue(transport.calls.isEmpty())
    }

    @Test
    fun httpAndNetworkErrorsAreClassifiedAccurately() {
        val nowMs = 1_700_000_000_000L
        val transport = RecordingUploadTransport()
        val repo = makeRepo(transport, nowMs = nowMs)
        val sample = LocationUploadSample("inc-1", 12.97, 77.59, 5.0, nowMs - 1_000L)

        // 401 -> Unauthenticated
        transport.handler = { RestResponse(401, """{"message":"JWT expired"}""") }
        assertTrue(repo.uploadLocationUpdate(sample) is LocationUploadResult.Unauthenticated)

        // 400 inactive incident -> InactiveIncident
        transport.handler = {
            RestResponse(400, """{"code":"P0001","message":"Location updates are only accepted while incident is active"}""")
        }
        assertTrue(repo.uploadLocationUpdate(sample) is LocationUploadResult.InactiveIncident)

        // 400 rate limit -> RateLimited
        transport.handler = {
            RestResponse(400, """{"code":"23514","message":"Location update rate limit exceeded (max 12 updates per 60 seconds per active incident)"}""")
        }
        assertTrue(repo.uploadLocationUpdate(sample) is LocationUploadResult.RateLimited)

        // 403 RLS -> Forbidden
        transport.handler = {
            RestResponse(403, """{"code":"42501","message":"new row violates row-level security policy"}""")
        }
        assertTrue(repo.uploadLocationUpdate(sample) is LocationUploadResult.Forbidden)

        // 503 -> TransientError
        transport.handler = { RestResponse(503, """{"error":"upstream timeout"}""") }
        val srvErr = repo.uploadLocationUpdate(sample)
        assertTrue(srvErr is LocationUploadResult.TransientError)
        assertEquals(503, (srvErr as LocationUploadResult.TransientError).statusCode)

        // Network exception -> TransientError
        transport.handler = { throw IOException("Connection reset") }
        val netErr = repo.uploadLocationUpdate(sample)
        assertTrue(netErr is LocationUploadResult.TransientError)
        assertEquals(null, (netErr as LocationUploadResult.TransientError).statusCode)
    }

    @Test
    fun notificationChannelAndIdsDoNotCollideWithSafeTimerOrSosAlerts() {
        assertEquals("safemesh_sos_live_tracking", SafeMeshNotificationManager.SOS_LIVE_TRACKING_CHANNEL_ID)
        assertEquals(3001, SafeMeshNotificationManager.SOS_LIVE_TRACKING_NOTIFICATION_ID)
        assertEquals(2001, SafeMeshNotificationManager.SAFE_TIMER_NOTIFICATION_ID)
        assertNotEquals(
            SafeMeshNotificationManager.SOS_LIVE_TRACKING_CHANNEL_ID,
            SafeMeshNotificationManager.SAFE_TIMER_CHANNEL_ID,
        )
        assertNotEquals(
            SafeMeshNotificationManager.SOS_LIVE_TRACKING_CHANNEL_ID,
            SafeMeshNotificationManager.SOS_CHANNEL_ID,
        )
        assertNotEquals(
            SafeMeshNotificationManager.SOS_LIVE_TRACKING_NOTIFICATION_ID,
            SafeMeshNotificationManager.SAFE_TIMER_NOTIFICATION_ID,
        )
        assertTrue(SafeMeshNotificationManager.SOS_ALERT_NOTIFICATION_TAG.isNotBlank())
    }
}
