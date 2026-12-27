package com.safemesh.app

import com.safemesh.app.data.AuthResult
import com.safemesh.app.data.AuthSession
import com.safemesh.app.data.AuthenticatedSession
import com.safemesh.app.data.CurrentFcmTokenReader
import com.safemesh.app.data.DeviceStateStore
import com.safemesh.app.data.DeviceSyncStatus
import com.safemesh.app.data.FcmTokenProvider
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SecretCipher
import com.safemesh.app.data.SupabaseAuthRepository
import com.safemesh.app.data.SupabaseAuthTransport
import com.safemesh.app.data.SupabaseDeviceRepository
import com.safemesh.app.data.SupabaseRestTransport
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class TestDeviceStateStore(
    private val cipher: SecretCipher? = null,
) : DeviceStateStore {
    private var encryptedBlob: String? = null
    private var plainSession: AuthSession? = null
    var pendingToken: String? = null
    var deviceId: String? = null
    var registeredToken: String? = null

    override fun getAuthenticatedSession(): AuthenticatedSession? =
        getAuthSession()?.toAuthenticatedSession()

    override fun getAuthSession(): AuthSession? {
        if (cipher != null) {
            val raw = encryptedBlob ?: return null
            val dec = cipher.decrypt(raw) ?: return null
            val obj = JSONObject(dec)
            return AuthSession(
                userId = obj.getString("user_id"),
                email = obj.getString("email"),
                accessToken = obj.getString("access_token"),
                refreshToken = obj.getString("refresh_token"),
                expiresAtEpochSec = obj.getLong("expires_at_epoch_sec"),
            )
        }
        return plainSession
    }

    override fun setAuthSession(session: AuthSession) {
        if (cipher != null) {
            val payload = JSONObject().apply {
                put("user_id", session.userId)
                put("email", session.email)
                put("access_token", session.accessToken)
                put("refresh_token", session.refreshToken)
                put("expires_at_epoch_sec", session.expiresAtEpochSec)
            }.toString()
            encryptedBlob = cipher.encrypt(payload)
        } else {
            plainSession = session
        }
    }

    fun rawStoredBlob(): String? = encryptedBlob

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
        encryptedBlob = null
        plainSession = null
    }
}

private class TestSecretCipher : SecretCipher {
    override fun encrypt(plaintext: String): String =
        "enc:" + Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))

    override fun decrypt(encoded: String): String? {
        if (!encoded.startsWith("enc:")) return null
        return String(Base64.getDecoder().decode(encoded.removePrefix("enc:")), Charsets.UTF_8)
    }
}

private class RecordingAuthTransport : SupabaseAuthTransport {
    val calls = mutableListOf<Triple<String, String, String?>>()
    var handler: (method: String, path: String, body: String?, bearer: String?) -> RestResponse =
        { _, _, _, _ -> RestResponse(200, "{}") }

    override fun request(
        method: String,
        pathWithQuery: String,
        jsonBody: String?,
        bearerToken: String?,
    ): RestResponse {
        calls.add(Triple(method, pathWithQuery, bearerToken))
        return handler(method, pathWithQuery, jsonBody, bearerToken)
    }
}

private class RecordingDeviceRestTransport : SupabaseRestTransport {
    val calls = mutableListOf<Triple<String, String, String?>>()
    var handler: (method: String, path: String, accessToken: String, body: String?) -> RestResponse =
        { _, _, _, _ -> RestResponse(200, "[]") }

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        calls.add(Triple(method, pathWithQuery, accessToken))
        return handler(method, pathWithQuery, accessToken, jsonBody)
    }
}

class SupabaseAuthRepositoryTest {

    private fun buildRepo(
        store: TestDeviceStateStore,
        authTransport: RecordingAuthTransport,
        deviceTransport: RecordingDeviceRestTransport,
        fcmToken: String? = "fcm-tok-123",
        nowEpochSec: () -> Long = { 1_700_000_000L },
        url: String = "https://jpksbnhikcpyyqmrhbys.supabase.co",
        anonKey: String = "anon-key-placeholder",
    ): SupabaseAuthRepository {
        val deviceRepo = SupabaseDeviceRepository(
            supabaseUrl = url,
            supabaseAnonKey = anonKey,
            stateStore = store,
            transport = deviceTransport,
            tokenProvider = object : FcmTokenProvider { override fun rotateToken(): String? = null },
            deviceNameProvider = { "Pixel Test" },
            appVersionProvider = { "1.0.0" },
        )
        return SupabaseAuthRepository(
            supabaseUrl = url,
            supabaseAnonKey = anonKey,
            stateStore = store,
            deviceRepository = deviceRepo,
            authTransport = authTransport,
            tokenReader = object : CurrentFcmTokenReader { override fun fetchCurrentToken(): String? = fcmToken },
            nowEpochSecProvider = nowEpochSec,
        )
    }

    @Test
    fun emptyEmailOrPasswordValidationRejectsBeforeNetwork() {
        val store = TestDeviceStateStore()
        val authTransport = RecordingAuthTransport()
        val deviceTransport = RecordingDeviceRestTransport()
        val repo = buildRepo(store, authTransport, deviceTransport)

        val emptyEmail = repo.signIn("", "secret123")
        assertTrue(emptyEmail is AuthResult.Error)
        assertTrue((emptyEmail as AuthResult.Error).message.contains("Email"))

        val emptyPassword = repo.signIn("citizen@example.com", "")
        assertTrue(emptyPassword is AuthResult.Error)
        assertTrue((emptyPassword as AuthResult.Error).message.contains("Password"))

        val shortSignUp = repo.signUp("citizen@example.com", "123")
        assertTrue(shortSignUp is AuthResult.Error)

        assertTrue(authTransport.calls.isEmpty())
    }

    @Test
    fun signUpConfirmationRequiredDoesNotPersistSession() {
        val store = TestDeviceStateStore()
        val authTransport = RecordingAuthTransport().apply {
            handler = { _, _, _, _ ->
                RestResponse(200, """{"id":"user-1","email":"citizen@example.com"}""")
            }
        }
        val repo = buildRepo(store, authTransport, RecordingDeviceRestTransport())

        val res = repo.signUp("citizen@example.com", "secret123")
        assertTrue(res is AuthResult.ConfirmationRequired)
        assertNull(store.getAuthSession())
    }

    @Test
    fun signInStoresEncryptedSessionAndRegistersFcmToken() {
        val cipher = TestSecretCipher()
        val store = TestDeviceStateStore(cipher)
        val authTransport = RecordingAuthTransport().apply {
            handler = { _, path, _, _ ->
                assertEquals("/auth/v1/token?grant_type=password", path)
                RestResponse(
                    200,
                    """{"access_token":"jwt-abc","refresh_token":"ref-abc","expires_in":3600,"user":{"id":"u-1","email":"citizen@example.com"}}""",
                )
            }
        }
        val deviceTransport = RecordingDeviceRestTransport().apply {
            handler = { method, path, accessToken, _ ->
                assertEquals("jwt-abc", accessToken)
                if (method == "GET") RestResponse(200, "[]")
                else if (method == "POST" && path == "/rest/v1/devices") {
                    RestResponse(201, """[{"id":"dev-1","user_id":"u-1","fcm_token":"fcm-tok-123"}]""")
                } else RestResponse(400, "{}")
            }
        }

        val repo = buildRepo(store, authTransport, deviceTransport)
        val res = repo.signIn("citizen@example.com", "secret123")

        assertTrue(res is AuthResult.SignedIn)
        val signedIn = res as AuthResult.SignedIn
        assertEquals("u-1", signedIn.session.userId)
        assertEquals(DeviceSyncStatus.Synced("dev-1", rotatedToken = false), signedIn.deviceSync)

        // Session stored via cipher (not plaintext) and never stores password
        val raw = store.rawStoredBlob()
        assertNotNull(raw)
        assertTrue(raw!!.startsWith("enc:"))
        assertFalse(raw.contains("jwt-abc"))
        assertFalse(raw.contains("secret123"))
    }

    @Test
    fun failedDeviceRegistrationPreservesSessionAndAllowsRetry() {
        val store = TestDeviceStateStore(TestSecretCipher())
        val authTransport = RecordingAuthTransport().apply {
            handler = { _, _, _, _ ->
                RestResponse(
                    200,
                    """{"access_token":"jwt-abc","refresh_token":"ref-abc","expires_in":3600,"user":{"id":"u-1","email":"citizen@example.com"}}""",
                )
            }
        }
        var failDevices = true
        val deviceTransport = RecordingDeviceRestTransport().apply {
            handler = { method, _, _, _ ->
                if (failDevices) RestResponse(503, "Service Unavailable")
                else if (method == "GET") RestResponse(200, "[]")
                else RestResponse(201, """[{"id":"dev-retry","user_id":"u-1"}]""")
            }
        }

        val repo = buildRepo(store, authTransport, deviceTransport)
        val signInRes = repo.signIn("citizen@example.com", "secret123") as AuthResult.SignedIn
        assertTrue(signInRes.deviceSync is DeviceSyncStatus.RetryNeeded)
        assertNotNull(store.getAuthSession())
        assertNull(store.getRegisteredDeviceId())

        failDevices = false
        val retryStatus = repo.retryDeviceRegistration()
        assertEquals(DeviceSyncStatus.Synced("dev-retry", rotatedToken = false), retryStatus)
        assertEquals("dev-retry", store.getRegisteredDeviceId())
    }

    @Test
    fun restoreSessionRefreshesExpiredTokenAndClearsOnInvalidRefresh() {
        val store = TestDeviceStateStore(TestSecretCipher()).apply {
            setAuthSession(
                AuthSession(
                    userId = "u-1",
                    email = "citizen@example.com",
                    accessToken = "old-jwt",
                    refreshToken = "old-refresh",
                    expiresAtEpochSec = 1_699_999_000L, // already expired at 1_700_000_000L
                ),
            )
        }

        var refreshStatus = 200
        val authTransport = RecordingAuthTransport().apply {
            handler = { _, path, _, _ ->
                assertEquals("/auth/v1/token?grant_type=refresh_token", path)
                if (refreshStatus == 200) {
                    RestResponse(
                        200,
                        """{"access_token":"new-jwt","refresh_token":"new-refresh","expires_in":3600,"user":{"id":"u-1","email":"citizen@example.com"}}""",
                    )
                } else {
                    RestResponse(400, """{"error":"invalid_grant"}""")
                }
            }
        }
        val deviceTransport = RecordingDeviceRestTransport().apply {
            handler = { method, _, accessToken, _ ->
                assertEquals("new-jwt", accessToken)
                if (method == "GET") RestResponse(200, "[]")
                else RestResponse(201, """[{"id":"dev-refreshed"}]""")
            }
        }

        val repo = buildRepo(store, authTransport, deviceTransport)
        val restored = repo.restoreSession()
        assertTrue(restored is AuthResult.SignedIn)
        assertEquals("new-jwt", (restored as AuthResult.SignedIn).session.accessToken)
        assertEquals("new-refresh", store.getAuthSession()!!.refreshToken)

        // Now force refresh expiration & 400 invalid_grant -> clears session cleanly
        store.setAuthSession(store.getAuthSession()!!.copy(expiresAtEpochSec = 100L))
        refreshStatus = 400
        val expiredRes = repo.restoreSession()
        assertTrue(expiredRes is AuthResult.SignedOut)
        assertNull(store.getAuthSession())
        assertNull(store.getRegisteredDeviceId())
    }

    @Test
    fun signOutDeactivatesOnlyCurrentDeviceBeforeClearingSession() {
        val store = TestDeviceStateStore(TestSecretCipher()).apply {
            setAuthSession(
                AuthSession(
                    userId = "u-1",
                    email = "citizen@example.com",
                    accessToken = "jwt-active",
                    refreshToken = "ref-active",
                    expiresAtEpochSec = 1_800_000_000L,
                ),
            )
            saveRegisteredDevice("dev-9", "tok-9")
        }

        val eventOrder = mutableListOf<String>()
        val deviceTransport = RecordingDeviceRestTransport().apply {
            handler = { method, path, accessToken, _ ->
                eventOrder.add("device:$method:$path:$accessToken")
                RestResponse(200, "[]")
            }
        }
        val authTransport = RecordingAuthTransport().apply {
            handler = { method, path, _, bearer ->
                eventOrder.add("auth:$method:$path:$bearer")
                RestResponse(204, "")
            }
        }

        val repo = buildRepo(store, authTransport, deviceTransport)
        val out = repo.signOut()

        assertTrue(out is AuthResult.SignedOut)
        assertNull(store.getAuthSession())
        assertNull(store.getRegisteredDeviceId())
        assertEquals(2, eventOrder.size)
        assertEquals("device:PATCH:/rest/v1/devices?id=eq.dev-9:jwt-active", eventOrder[0])
        assertEquals("auth:POST:/auth/v1/logout:jwt-active", eventOrder[1])
    }
}
