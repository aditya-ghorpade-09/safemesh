package com.safemesh.app.data

import android.content.Context
import com.google.firebase.messaging.FirebaseMessaging
import com.safemesh.app.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

interface SupabaseAuthTransport {
    fun request(
        method: String,
        pathWithQuery: String,
        jsonBody: String? = null,
        bearerToken: String? = null,
    ): RestResponse
}

interface CurrentFcmTokenReader {
    fun fetchCurrentToken(): String?
}

class HttpSupabaseAuthTransport(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
) : SupabaseAuthTransport {
    override fun request(
        method: String,
        pathWithQuery: String,
        jsonBody: String?,
        bearerToken: String?,
    ): RestResponse {
        val baseUrl = supabaseUrl.trimEnd('/')
        val url = URL("$baseUrl$pathWithQuery")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("apikey", supabaseAnonKey)
            setRequestProperty("Accept", "application/json")
            if (!bearerToken.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }

        return try {
            if (jsonBody != null) {
                conn.outputStream.use { os ->
                    os.write(jsonBody.toByteArray(StandardCharsets.UTF_8))
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            RestResponse(statusCode = code, body = body)
        } finally {
            conn.disconnect()
        }
    }
}

class FirebaseCurrentTokenReader : CurrentFcmTokenReader {
    override fun fetchCurrentToken(): String? {
        val latch = CountDownLatch(1)
        var token: String? = null
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            if (task.isSuccessful) {
                token = task.result?.trim()?.takeIf { it.isNotEmpty() }
            }
            latch.countDown()
        }
        if (!latch.await(10, TimeUnit.SECONDS)) {
            return null
        }
        return token
    }
}

sealed class DeviceSyncStatus {
    data class Synced(val deviceId: String, val rotatedToken: Boolean) : DeviceSyncStatus()
    data object TokenPending : DeviceSyncStatus()
    data class RetryNeeded(val message: String) : DeviceSyncStatus()
}

sealed class AuthResult {
    data class SignedIn(
        val session: AuthSession,
        val deviceSync: DeviceSyncStatus,
    ) : AuthResult()

    data class ConfirmationRequired(val message: String) : AuthResult()
    data class SignedOut(val message: String? = null) : AuthResult()
    data class Error(val message: String) : AuthResult()
}

/**
 * Handles Supabase email/password authentication, token refresh, session restoration,
 * and authenticated FCM device registration/deactivation without storing passwords
 * or bypassing RLS.
 */
class SupabaseAuthRepository(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
    private val stateStore: DeviceStateStore,
    private val deviceRepository: SupabaseDeviceRepository,
    private val authTransport: SupabaseAuthTransport = HttpSupabaseAuthTransport(supabaseUrl, supabaseAnonKey),
    private val tokenReader: CurrentFcmTokenReader = FirebaseCurrentTokenReader(),
    private val nowEpochSecProvider: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    fun signUp(email: String, password: String): AuthResult {
        val validationError = validateCredentials(email, password, isSignUp = true)
        if (validationError != null) return AuthResult.Error(validationError)
        if (isConfigMissing()) return AuthResult.Error(MISSING_CONFIG_MESSAGE)

        val payload = JSONObject().apply {
            put("email", email.trim())
            put("password", password)
        }.toString()

        val res = runCatching {
            authTransport.request("POST", "/auth/v1/signup", jsonBody = payload)
        }.getOrElse {
            return AuthResult.Error("Network error during sign-up. Please check your connection.")
        }

        if (res.statusCode !in 200..299) {
            return AuthResult.Error(parseAuthError(res, "Sign-up failed."))
        }

        val session = parseSessionResponse(res.body)
        if (session == null) {
            return AuthResult.ConfirmationRequired(
                "Account created. Please confirm your email if required, then sign in.",
            )
        }

        stateStore.setAuthSession(session)
        val syncStatus = syncCurrentDeviceToken()
        return AuthResult.SignedIn(session = session, deviceSync = syncStatus)
    }

    fun signIn(email: String, password: String): AuthResult {
        val validationError = validateCredentials(email, password, isSignUp = false)
        if (validationError != null) return AuthResult.Error(validationError)
        if (isConfigMissing()) return AuthResult.Error(MISSING_CONFIG_MESSAGE)

        val payload = JSONObject().apply {
            put("email", email.trim())
            put("password", password)
        }.toString()

        val res = runCatching {
            authTransport.request("POST", "/auth/v1/token?grant_type=password", jsonBody = payload)
        }.getOrElse {
            return AuthResult.Error("Network error during sign-in. Please check your connection.")
        }

        if (res.statusCode !in 200..299) {
            return AuthResult.Error(parseAuthError(res, "Invalid email or password."))
        }

        val session = parseSessionResponse(res.body)
            ?: return AuthResult.Error("Authentication succeeded but no session was returned.")

        stateStore.setAuthSession(session)
        val syncStatus = syncCurrentDeviceToken()
        return AuthResult.SignedIn(session = session, deviceSync = syncStatus)
    }

    fun restoreSession(): AuthResult {
        val stored = stateStore.getAuthSession() ?: return AuthResult.SignedOut()
        if (isConfigMissing()) {
            return AuthResult.SignedIn(
                session = stored,
                deviceSync = DeviceSyncStatus.RetryNeeded("Supabase anon key is missing in local.properties."),
            )
        }

        val activeSession = if (stored.isExpiringSoon(nowEpochSecProvider())) {
            val refreshRes = refreshStoredSession(stored.refreshToken)
            when (refreshRes) {
                is RefreshOutcome.Refreshed -> {
                    stateStore.setAuthSession(refreshRes.session)
                    refreshRes.session
                }
                is RefreshOutcome.InvalidSession -> {
                    stateStore.clearDeviceRegistration()
                    stateStore.clearSession()
                    return AuthResult.SignedOut("Your session expired. Please sign in again.")
                }
                is RefreshOutcome.TransientFailure -> {
                    return AuthResult.SignedIn(
                        session = stored,
                        deviceSync = DeviceSyncStatus.RetryNeeded("Session refresh failed temporarily; retry when online."),
                    )
                }
            }
        } else {
            stored
        }

        val syncStatus = syncCurrentDeviceToken()
        return AuthResult.SignedIn(session = activeSession, deviceSync = syncStatus)
    }

    fun retryDeviceRegistration(): DeviceSyncStatus = syncCurrentDeviceToken()

    fun getFreshAccessToken(): String? {
        val stored = stateStore.getAuthSession() ?: return null
        if (!stored.isExpiringSoon(nowEpochSecProvider())) {
            return stored.accessToken
        }
        if (isConfigMissing()) return stored.accessToken
        return when (val res = refreshStoredSession(stored.refreshToken)) {
            is RefreshOutcome.Refreshed -> {
                stateStore.setAuthSession(res.session)
                res.session.accessToken
            }
            is RefreshOutcome.InvalidSession -> {
                stateStore.clearDeviceRegistration()
                stateStore.clearSession()
                null
            }
            is RefreshOutcome.TransientFailure -> stored.accessToken
        }
    }

    fun signOut(): AuthResult {
        val stored = stateStore.getAuthSession()
        if (stored == null) {
            stateStore.clearDeviceRegistration()
            stateStore.clearSession()
            return AuthResult.SignedOut()
        }

        // If access token is expired, refresh once first so device deactivation passes RLS cleanly.
        var bearerForLogout = stored.accessToken
        if (stored.isExpiringSoon(nowEpochSecProvider()) && !isConfigMissing()) {
            val refreshed = refreshStoredSession(stored.refreshToken)
            if (refreshed is RefreshOutcome.Refreshed) {
                stateStore.setAuthSession(refreshed.session)
                bearerForLogout = refreshed.session.accessToken
            }
        }

        runCatching {
            deviceRepository.deactivateCurrentDeviceOnLogout()
        }

        if (!isConfigMissing()) {
            runCatching {
                authTransport.request(
                    method = "POST",
                    pathWithQuery = "/auth/v1/logout",
                    jsonBody = "{}",
                    bearerToken = bearerForLogout,
                )
            }
        }

        stateStore.clearDeviceRegistration()
        stateStore.clearSession()
        return AuthResult.SignedOut("Signed out.")
    }

    private fun syncCurrentDeviceToken(): DeviceSyncStatus {
        val token = stateStore.getPendingFcmToken()
            ?: runCatching { tokenReader.fetchCurrentToken() }.getOrNull()
            ?: return DeviceSyncStatus.TokenPending

        val regRes = runCatching {
            deviceRepository.registerTokenForCurrentUser(token)
        }.getOrElse { err ->
            return DeviceSyncStatus.RetryNeeded(
                "Device registration failed (${err.javaClass.simpleName}); session preserved.",
            )
        }

        return when (regRes) {
            is DeviceRegistrationResult.Registered ->
                DeviceSyncStatus.Synced(deviceId = regRes.deviceId, rotatedToken = regRes.rotatedToken)
            DeviceRegistrationResult.SkippedMissingConfig ->
                DeviceSyncStatus.RetryNeeded("Supabase config missing; device registration pending.")
            DeviceRegistrationResult.SkippedUnauthenticated ->
                DeviceSyncStatus.RetryNeeded("Authentication session unavailable.")
            is DeviceRegistrationResult.Failed ->
                DeviceSyncStatus.RetryNeeded("Device registration failed (${regRes.reason}); tap Retry to sync.")
        }
    }

    private sealed class RefreshOutcome {
        data class Refreshed(val session: AuthSession) : RefreshOutcome()
        data object InvalidSession : RefreshOutcome()
        data object TransientFailure : RefreshOutcome()
    }

    private fun refreshStoredSession(refreshToken: String): RefreshOutcome {
        val payload = JSONObject().apply {
            put("refresh_token", refreshToken)
        }.toString()

        val res = runCatching {
            authTransport.request("POST", "/auth/v1/token?grant_type=refresh_token", jsonBody = payload)
        }.getOrElse {
            return RefreshOutcome.TransientFailure
        }

        if (res.statusCode in 200..299) {
            val refreshed = parseSessionResponse(res.body)
            return if (refreshed != null) {
                RefreshOutcome.Refreshed(refreshed)
            } else {
                RefreshOutcome.InvalidSession
            }
        }

        return if (res.statusCode in 400..499) {
            RefreshOutcome.InvalidSession
        } else {
            RefreshOutcome.TransientFailure
        }
    }

    private fun parseSessionResponse(rawBody: String): AuthSession? {
        val root = runCatching { JSONObject(rawBody) }.getOrNull() ?: return null
        val accessToken = root.optString("access_token", "").trim()
        val refreshToken = root.optString("refresh_token", "").trim()
        val userObj = root.optJSONObject("user") ?: return null
        val userId = userObj.optString("id", "").trim()
        val email = userObj.optString("email", "").trim()

        if (accessToken.isEmpty() || refreshToken.isEmpty() || userId.isEmpty()) {
            return null
        }

        val now = nowEpochSecProvider()
        val expiresAt = when {
            root.has("expires_at") && !root.isNull("expires_at") -> root.optLong("expires_at", now + 3600L)
            root.has("expires_in") -> now + root.optLong("expires_in", 3600L)
            else -> now + 3600L
        }

        return AuthSession(
            userId = userId,
            email = email,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtEpochSec = expiresAt,
        )
    }

    private fun validateCredentials(email: String, password: String, isSignUp: Boolean): String? {
        val trimmedEmail = email.trim()
        if (trimmedEmail.isEmpty()) return "Email is required."
        if (!trimmedEmail.contains("@") || !trimmedEmail.substringAfter("@").contains(".")) {
            return "Enter a valid email address."
        }
        if (password.isEmpty()) return "Password is required."
        if (isSignUp && password.length < 6) {
            return "Password must be at least 6 characters."
        }
        return null
    }

    private fun parseAuthError(res: RestResponse, fallback: String): String {
        val parsed = runCatching { JSONObject(res.body) }.getOrNull()
        val msg = listOf("msg", "error_description", "message", "error")
            .firstNotNullOfOrNull { key ->
                parsed?.optString(key, "")?.trim()?.takeIf { it.isNotEmpty() }
            }
        return msg ?: "$fallback (HTTP ${res.statusCode})"
    }

    private fun isConfigMissing(): Boolean =
        supabaseUrl.isBlank() || supabaseAnonKey.isBlank()

    companion object {
        private const val MISSING_CONFIG_MESSAGE =
            "Supabase URL or anon key is not configured in android/local.properties."

        fun create(context: Context): SupabaseAuthRepository {
            val store = SharedPrefsDeviceStateStore(context)
            val deviceRepo = SupabaseDeviceRepository(
                supabaseUrl = BuildConfig.SUPABASE_URL,
                supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY,
                stateStore = store,
            )
            return SupabaseAuthRepository(
                supabaseUrl = BuildConfig.SUPABASE_URL,
                supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY,
                stateStore = store,
                deviceRepository = deviceRepo,
            )
        }
    }
}
