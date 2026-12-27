package com.safemesh.app

import com.safemesh.app.data.AuthSession
import com.safemesh.app.data.AuthenticatedSession
import com.safemesh.app.data.DeviceRegistrationResult
import com.safemesh.app.data.DeviceStateStore
import com.safemesh.app.data.FcmTokenProvider
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SupabaseDeviceRepository
import com.safemesh.app.data.SupabaseRestTransport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class InMemoryDeviceStateStore : DeviceStateStore {
    var session: AuthenticatedSession? = null
    var fullSession: AuthSession? = null
    var pendingToken: String? = null
    var deviceId: String? = null
    var registeredToken: String? = null

    override fun getAuthenticatedSession(): AuthenticatedSession? =
        session ?: fullSession?.toAuthenticatedSession()
    override fun getAuthSession(): AuthSession? = fullSession
    override fun setAuthSession(session: AuthSession) {
        fullSession = session
        this.session = session.toAuthenticatedSession()
    }
    override fun savePendingFcmToken(token: String) { pendingToken = token }
    override fun getPendingFcmToken(): String? = pendingToken
    override fun saveRegisteredDevice(deviceId: String, token: String) {
        this.deviceId = deviceId
        this.registeredToken = token
        this.pendingToken = token
    }
    override fun getRegisteredDeviceId(): String? = deviceId
    override fun getRegisteredFcmToken(): String? = registeredToken
    override fun clearDeviceRegistration() {
        deviceId = null
        registeredToken = null
    }
    override fun clearSession() {
        session = null
    }
}

private data class RecordedRequest(
    val method: String,
    val pathWithQuery: String,
    val accessToken: String,
    val body: String?,
)

private class FakeSupabaseTransport : SupabaseRestTransport {
    val requests = mutableListOf<RecordedRequest>()
    var handler: (RecordedRequest) -> RestResponse = { RestResponse(200, "[]") }

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        val req = RecordedRequest(method, pathWithQuery, accessToken, jsonBody)
        requests.add(req)
        return handler(req)
    }
}

class SupabaseDeviceRepositoryTest {

    @Test
    fun unauthenticatedRegistrationStoresPendingTokenAndSkipsNetwork() {
        val store = InMemoryDeviceStateStore()
        val transport = FakeSupabaseTransport()
        val repo = SupabaseDeviceRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            stateStore = store,
            transport = transport,
            tokenProvider = object : FcmTokenProvider { override fun rotateToken(): String? = null },
            deviceNameProvider = { "Pixel Test" },
            appVersionProvider = { "1.0.0" },
        )

        val res = repo.registerTokenForCurrentUser("fcm-token-1")
        assertEquals(DeviceRegistrationResult.SkippedUnauthenticated, res)
        assertEquals("fcm-token-1", store.getPendingFcmToken())
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun authenticatedRegistrationInsertsDeviceAndRefreshesOnNewToken() {
        val store = InMemoryDeviceStateStore().apply {
            session = AuthenticatedSession("user-1", "jwt-user-1")
        }
        val transport = FakeSupabaseTransport()
        val dbRows = mutableListOf<JSONObject>()

        transport.handler = { req ->
            when {
                req.method == "GET" && req.pathWithQuery.startsWith("/rest/v1/devices") -> {
                    val tokenParam = req.pathWithQuery.substringAfter("fcm_token=eq.").substringBefore("&")
                    val matched = dbRows.filter { it.getString("fcm_token") == tokenParam && it.getString("user_id") == "user-1" }
                    RestResponse(200, JSONArray(matched).toString())
                }
                req.method == "POST" && req.pathWithQuery == "/rest/v1/devices" -> {
                    val row = JSONObject(req.body!!).apply { put("id", "dev-${dbRows.size + 1}") }
                    dbRows.add(row)
                    RestResponse(201, JSONArray(listOf(row)).toString())
                }
                req.method == "PATCH" && req.pathWithQuery.startsWith("/rest/v1/devices") -> {
                    RestResponse(200, "[]")
                }
                else -> RestResponse(404, "{}")
            }
        }

        val repo = SupabaseDeviceRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            stateStore = store,
            transport = transport,
            tokenProvider = object : FcmTokenProvider { override fun rotateToken(): String? = null },
            deviceNameProvider = { "Pixel Test" },
            appVersionProvider = { "1.0.0" },
        )

        val first = repo.registerTokenForCurrentUser("tok-a")
        assertEquals(DeviceRegistrationResult.Registered("dev-1", rotatedToken = false), first)
        assertEquals("tok-a", store.getRegisteredFcmToken())

        val second = repo.registerTokenForCurrentUser("tok-b")
        assertEquals(DeviceRegistrationResult.Registered("dev-2", rotatedToken = false), second)
        assertEquals("tok-b", store.getRegisteredFcmToken())
        // Stale token deactivation PATCH issued for tok-a
        assertTrue(transport.requests.any { it.method == "PATCH" && it.pathWithQuery.contains("fcm_token=eq.tok-a") })
    }

    @Test
    fun uniqueConstraintConflictOnSharedDeviceRotatesFcmTokenWithoutBypassingRls() {
        val store = InMemoryDeviceStateStore().apply {
            session = AuthenticatedSession("user-2", "jwt-user-2")
        }
        val transport = FakeSupabaseTransport()
        transport.handler = { req ->
            when {
                req.method == "GET" -> RestResponse(200, "[]")
                req.method == "POST" && req.body!!.contains("\"shared-tok\"") ->
                    RestResponse(409, """{"code":"23505","message":"duplicate key value violates unique constraint"}""")
                req.method == "POST" && req.body!!.contains("\"rotated-fresh-tok\"") ->
                    RestResponse(201, """[{"id":"dev-user-2","user_id":"user-2","fcm_token":"rotated-fresh-tok"}]""")
                else -> RestResponse(400, "{}")
            }
        }

        val repo = SupabaseDeviceRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            stateStore = store,
            transport = transport,
            tokenProvider = object : FcmTokenProvider { override fun rotateToken(): String = "rotated-fresh-tok" },
            deviceNameProvider = { "Pixel Test" },
            appVersionProvider = { "1.0.0" },
        )

        val res = repo.registerTokenForCurrentUser("shared-tok")
        assertEquals(DeviceRegistrationResult.Registered("dev-user-2", rotatedToken = true), res)
        assertEquals("rotated-fresh-tok", store.getRegisteredFcmToken())
    }

    @Test
    fun logoutDeactivatesCurrentDeviceUnderRlsAndClearsSession() {
        val store = InMemoryDeviceStateStore().apply {
            session = AuthenticatedSession("user-1", "jwt-user-1")
            saveRegisteredDevice("dev-1", "tok-1")
        }
        val transport = FakeSupabaseTransport()
        transport.handler = { req ->
            if (req.method == "PATCH" && req.pathWithQuery == "/rest/v1/devices?id=eq.dev-1") {
                val body = JSONObject(req.body!!)
                assertFalse(body.getBoolean("is_active"))
                RestResponse(200, "[]")
            } else {
                RestResponse(400, "{}")
            }
        }

        val repo = SupabaseDeviceRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            stateStore = store,
            transport = transport,
            tokenProvider = object : FcmTokenProvider { override fun rotateToken(): String? = null },
        )

        assertTrue(repo.deactivateCurrentDeviceOnLogout())
        assertNull(store.getAuthenticatedSession())
        assertNull(store.getRegisteredDeviceId())
    }

    @Test
    fun deliveryReceiptCallsAuthenticatedRpcOnlyWhenKeyAndSessionPresent() {
        val store = InMemoryDeviceStateStore()
        val transport = FakeSupabaseTransport()
        val repo = SupabaseDeviceRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon-placeholder",
            stateStore = store,
            transport = transport,
            tokenProvider = object : FcmTokenProvider { override fun rotateToken(): String? = null },
        )

        // Without session -> does not call RPC
        assertFalse(repo.recordDeliveryReceipt("fcm_push:inc1:dev1"))
        assertTrue(transport.requests.isEmpty())

        // With session -> calls record_fcm_delivery_receipt RPC
        store.session = AuthenticatedSession("user-1", "jwt-user-1")
        transport.handler = { req ->
            assertEquals("/rest/v1/rpc/record_fcm_delivery_receipt", req.pathWithQuery)
            assertEquals("fcm_push:inc1:dev1", JSONObject(req.body!!).getString("p_idempotency_key"))
            RestResponse(200, "true")
        }
        assertTrue(repo.recordDeliveryReceipt("fcm_push:inc1:dev1"))
    }
}
