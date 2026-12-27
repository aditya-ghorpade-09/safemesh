package com.safemesh.app

import com.safemesh.app.data.PinStatusFetchResult
import com.safemesh.app.data.PinUpdateResult
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SafetyPinInputValidator
import com.safemesh.app.data.SafetyPinRepository
import com.safemesh.app.data.SupabaseRestTransport
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakePinTransport : SupabaseRestTransport {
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

class SafetyPinRepositoryTest {

    @Test
    fun inputValidatorChecksLengthDigitsConfirmationAndCurrentPin() {
        assertNotNull(SafetyPinInputValidator.validateForSetOrChange(false, "", "123", "123"))
        assertNotNull(SafetyPinInputValidator.validateForSetOrChange(false, "", "1234567", "1234567"))
        assertNotNull(SafetyPinInputValidator.validateForSetOrChange(false, "", "12ab", "12ab"))
        assertNotNull(SafetyPinInputValidator.validateForSetOrChange(false, "", "1234", "1235"))
        assertNull(SafetyPinInputValidator.validateForSetOrChange(false, "", "1234", "1234"))

        // Existing PIN requires valid 4-6 digit current PIN
        assertNotNull(SafetyPinInputValidator.validateForSetOrChange(true, "", "5678", "5678"))
        assertNull(SafetyPinInputValidator.validateForSetOrChange(true, "1234", "5678", "5678"))
    }

    @Test
    fun fetchOwnPinStatusReadsSafeProfilesOnlyForAuthenticatedUser() {
        val transport = FakePinTransport().apply {
            handler = { method, path, token, _ ->
                assertEquals("GET", method)
                assertEquals("jwt-u1", token)
                assertTrue(path.startsWith("/rest/v1/safe_profiles"))
                assertTrue(path.contains("id=eq.u-1"))
                RestResponse(200, """[{"has_safety_pin":true,"pin_updated_at":"2026-12-25T08:00:00Z"}]""")
            }
        }
        val repo = SafetyPinRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = transport,
            accessTokenProvider = { "jwt-u1" },
            userIdProvider = { "u-1" },
        )

        val res = repo.fetchOwnPinStatus()
        assertTrue(res is PinStatusFetchResult.Loaded)
        val status = (res as PinStatusFetchResult.Loaded).status
        assertTrue(status.hasSafetyPin)
        assertEquals("2026-12-25T08:00:00Z", status.pinUpdatedAt)
    }

    @Test
    fun initialPinSetAndExistingPinChangeSendExactEdgeFunctionContract() {
        val transport = FakePinTransport()
        val repo = SafetyPinRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = transport,
            accessTokenProvider = { "jwt-u1" },
            userIdProvider = { "u-1" },
        )

        // Create initial PIN (no current_pin sent)
        transport.handler = { method, path, token, body ->
            assertEquals("POST", method)
            assertEquals("/functions/v1/manage-safety-pin", path)
            assertEquals("jwt-u1", token)
            val json = JSONObject(body!!)
            assertEquals("set", json.getString("action"))
            assertEquals("1357", json.getString("pin"))
            assertEquals(false, json.has("current_pin"))
            RestResponse(200, """{"success":true,"has_safety_pin":true}""")
        }
        val created = repo.setOrUpdateSafetyPin(false, "", "1357", "1357")
        assertTrue(created is PinUpdateResult.Success)
        assertTrue((created as PinUpdateResult.Success).hasSafetyPin)

        // Change existing PIN (includes current_pin)
        transport.handler = { _, _, _, body ->
            val json = JSONObject(body!!)
            assertEquals("set", json.getString("action"))
            assertEquals("2468", json.getString("pin"))
            assertEquals("1357", json.getString("current_pin"))
            RestResponse(200, """{"success":true,"has_safety_pin":true}""")
        }
        val updated = repo.setOrUpdateSafetyPin(true, "1357", "2468", "2468")
        assertTrue(updated is PinUpdateResult.Success)
    }

    @Test
    fun backendRejectionsExpiredSessionAndNetworkFailureAreHandledSafely() {
        val transport = FakePinTransport()
        val repo = SafetyPinRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = transport,
            accessTokenProvider = { "jwt-u1" },
            userIdProvider = { "u-1" },
        )

        transport.handler = { _, _, _, _ ->
            RestResponse(403, """{"error":"Current Safety PIN is incorrect","remaining_attempts":4}""")
        }
        val wrong = repo.setOrUpdateSafetyPin(true, "0000", "2468", "2468")
        assertTrue(wrong is PinUpdateResult.IncorrectCurrentPin)
        assertEquals(4, (wrong as PinUpdateResult.IncorrectCurrentPin).remainingAttempts)

        transport.handler = { _, _, _, _ ->
            RestResponse(429, """{"error":"Too many failed PIN attempts. Try again later.","rate_limited":true}""")
        }
        assertTrue(repo.setOrUpdateSafetyPin(true, "0000", "2468", "2468") is PinUpdateResult.RateLimited)

        transport.handler = { _, _, _, _ -> throw IOException("timeout") }
        assertTrue(repo.setOrUpdateSafetyPin(false, "", "2468", "2468") is PinUpdateResult.Failed)

        val expiredRepo = SafetyPinRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            transport = transport,
            accessTokenProvider = { null },
            userIdProvider = { "u-1" },
        )
        assertTrue(expiredRepo.setOrUpdateSafetyPin(false, "", "2468", "2468") is PinUpdateResult.Failed)
    }
}
