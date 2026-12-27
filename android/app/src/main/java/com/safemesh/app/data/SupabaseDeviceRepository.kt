package com.safemesh.app.data

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.safemesh.app.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

data class RestResponse(
    val statusCode: Int,
    val body: String,
)

interface SupabaseRestTransport {
    fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): RestResponse
}

interface FcmTokenProvider {
    fun rotateToken(): String?
}

sealed class DeviceRegistrationResult {
    data class Registered(val deviceId: String, val rotatedToken: Boolean) : DeviceRegistrationResult()
    data object SkippedUnauthenticated : DeviceRegistrationResult()
    data object SkippedMissingConfig : DeviceRegistrationResult()
    data class Failed(val reason: String) : DeviceRegistrationResult()
}

class HttpSupabaseRestTransport(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
) : SupabaseRestTransport {
    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        val baseUrl = supabaseUrl.trimEnd('/')
        val url = URL("$baseUrl$pathWithQuery")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("apikey", supabaseAnonKey)
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Accept", "application/json")
            for ((k, v) in extraHeaders) {
                setRequestProperty(k, v)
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

class FirebaseFcmTokenProvider : FcmTokenProvider {
    override fun rotateToken(): String? {
        val messaging = FirebaseMessaging.getInstance()
        val deleteLatch = CountDownLatch(1)
        var deleteSucceeded = false
        messaging.deleteToken().addOnCompleteListener { task ->
            deleteSucceeded = task.isSuccessful
            deleteLatch.countDown()
        }
        if (!deleteLatch.await(10, TimeUnit.SECONDS) || !deleteSucceeded) {
            return null
        }

        val tokenLatch = CountDownLatch(1)
        var nextToken: String? = null
        messaging.token.addOnCompleteListener { task ->
            if (task.isSuccessful) {
                nextToken = task.result?.trim()?.takeIf { it.isNotEmpty() }
            }
            tokenLatch.countDown()
        }
        if (!tokenLatch.await(10, TimeUnit.SECONDS)) {
            return null
        }
        return nextToken
    }
}

/**
 * Authenticated Supabase client for `public.devices` registration, token refresh,
 * logout deactivation, and genuine `record_fcm_delivery_receipt` confirmation.
 * Uses only `SUPABASE_URL`, `SUPABASE_ANON_KEY`, and the user's Supabase Auth JWT;
 * never embeds service-role keys and strictly respects RLS.
 */
class SupabaseDeviceRepository(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
    private val stateStore: DeviceStateStore,
    private val transport: SupabaseRestTransport = HttpSupabaseRestTransport(supabaseUrl, supabaseAnonKey),
    private val tokenProvider: FcmTokenProvider = FirebaseFcmTokenProvider(),
    private val deviceNameProvider: () -> String = { "${Build.MANUFACTURER} ${Build.MODEL}".trim() },
    private val appVersionProvider: () -> String = { BuildConfig.VERSION_NAME },
) {
    fun registerTokenForCurrentUser(
        token: String,
        allowConflictRotation: Boolean = true,
    ): DeviceRegistrationResult {
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) {
            return DeviceRegistrationResult.Failed("blank_token")
        }

        stateStore.savePendingFcmToken(trimmedToken)
        val session = stateStore.getAuthenticatedSession()
            ?: return DeviceRegistrationResult.SkippedUnauthenticated

        if (supabaseUrl.isBlank() || supabaseAnonKey.isBlank()) {
            return DeviceRegistrationResult.SkippedMissingConfig
        }

        return registerWithOptionalRotation(
            session = session,
            candidateToken = trimmedToken,
            allowConflictRotation = allowConflictRotation,
            rotatedFromConflict = false,
        )
    }

    private fun registerWithOptionalRotation(
        session: AuthenticatedSession,
        candidateToken: String,
        allowConflictRotation: Boolean,
        rotatedFromConflict: Boolean,
    ): DeviceRegistrationResult {
        val previousToken = stateStore.getRegisteredFcmToken()
        val encodedToken = urlEncode(candidateToken)
        val lookupRes = transport.request(
            method = "GET",
            pathWithQuery = "/rest/v1/devices?select=id,user_id,is_active&fcm_token=eq.$encodedToken&limit=1",
            accessToken = session.accessToken,
        )

        if (lookupRes.statusCode !in 200..299) {
            return DeviceRegistrationResult.Failed("lookup_http_${lookupRes.statusCode}")
        }

        val rows = JSONArray(lookupRes.body)
        val nowIso = Instant.now().toString()
        val deviceId: String

        if (rows.length() > 0) {
            val existingId = rows.getJSONObject(0).getString("id")
            val patchPayload = JSONObject().apply {
                put("is_active", true)
                put("platform", "android")
                put("device_name", deviceNameProvider())
                put("app_version", appVersionProvider())
                put("last_seen_at", nowIso)
            }
            val patchRes = transport.request(
                method = "PATCH",
                pathWithQuery = "/rest/v1/devices?id=eq.${urlEncode(existingId)}",
                accessToken = session.accessToken,
                jsonBody = patchPayload.toString(),
                extraHeaders = mapOf("Prefer" to "return=representation"),
            )
            if (patchRes.statusCode !in 200..299) {
                return DeviceRegistrationResult.Failed("update_http_${patchRes.statusCode}")
            }
            deviceId = existingId
        } else {
            val insertPayload = JSONObject().apply {
                put("user_id", session.userId)
                put("fcm_token", candidateToken)
                put("platform", "android")
                put("device_name", deviceNameProvider())
                put("app_version", appVersionProvider())
                put("is_active", true)
                put("last_seen_at", nowIso)
            }
            val insertRes = transport.request(
                method = "POST",
                pathWithQuery = "/rest/v1/devices",
                accessToken = session.accessToken,
                jsonBody = insertPayload.toString(),
                extraHeaders = mapOf("Prefer" to "return=representation"),
            )

            // Handle global UNIQUE constraint on `fcm_token` if another user previously owned
            // this physical device token (hidden by RLS): rotate Firebase token cleanly.
            if (isUniqueTokenConflict(insertRes)) {
                if (!allowConflictRotation) {
                    return DeviceRegistrationResult.Failed("unique_token_conflict")
                }
                val freshToken = tokenProvider.rotateToken()
                    ?: return DeviceRegistrationResult.Failed("token_rotation_failed")
                if (freshToken == candidateToken) {
                    return DeviceRegistrationResult.Failed("unique_token_conflict_same_token")
                }
                return registerWithOptionalRotation(
                    session = session,
                    candidateToken = freshToken,
                    allowConflictRotation = false,
                    rotatedFromConflict = true,
                )
            }

            if (insertRes.statusCode !in 200..299) {
                return DeviceRegistrationResult.Failed("insert_http_${insertRes.statusCode}")
            }

            val insertedArr = JSONArray(insertRes.body)
            if (insertedArr.length() == 0) {
                return DeviceRegistrationResult.Failed("insert_empty_representation")
            }
            deviceId = insertedArr.getJSONObject(0).getString("id")
        }

        if (previousToken != null && previousToken != candidateToken) {
            deactivateSpecificToken(session, previousToken)
        }

        stateStore.saveRegisteredDevice(deviceId, candidateToken)
        return DeviceRegistrationResult.Registered(deviceId = deviceId, rotatedToken = rotatedFromConflict)
    }

    fun deactivateCurrentDeviceOnLogout(): Boolean {
        val session = stateStore.getAuthenticatedSession()
        val deviceId = stateStore.getRegisteredDeviceId()
        val registeredToken = stateStore.getRegisteredFcmToken() ?: stateStore.getPendingFcmToken()

        var deactivated = false
        if (session != null && supabaseUrl.isNotBlank() && supabaseAnonKey.isNotBlank()) {
            val filter = when {
                deviceId != null -> "id=eq.${urlEncode(deviceId)}"
                registeredToken != null -> "user_id=eq.${urlEncode(session.userId)}&fcm_token=eq.${urlEncode(registeredToken)}"
                else -> null
            }
            if (filter != null) {
                val payload = JSONObject().apply {
                    put("is_active", false)
                    put("last_seen_at", Instant.now().toString())
                }
                val res = transport.request(
                    method = "PATCH",
                    pathWithQuery = "/rest/v1/devices?$filter",
                    accessToken = session.accessToken,
                    jsonBody = payload.toString(),
                )
                deactivated = res.statusCode in 200..299
            }
        }

        stateStore.clearDeviceRegistration()
        stateStore.clearSession()
        return deactivated
    }

    fun recordDeliveryReceipt(idempotencyKey: String): Boolean {
        val key = idempotencyKey.trim()
        if (key.isEmpty()) return false

        val session = stateStore.getAuthenticatedSession() ?: return false
        if (supabaseUrl.isBlank() || supabaseAnonKey.isBlank()) return false

        val payload = JSONObject().apply {
            put("p_idempotency_key", key)
        }
        val res = transport.request(
            method = "POST",
            pathWithQuery = "/rest/v1/rpc/record_fcm_delivery_receipt",
            accessToken = session.accessToken,
            jsonBody = payload.toString(),
        )
        return res.statusCode in 200..299 && res.body.trim() == "true"
    }

    private fun deactivateSpecificToken(session: AuthenticatedSession, oldToken: String) {
        val payload = JSONObject().apply {
            put("is_active", false)
            put("last_seen_at", Instant.now().toString())
        }
        transport.request(
            method = "PATCH",
            pathWithQuery = "/rest/v1/devices?user_id=eq.${urlEncode(session.userId)}&fcm_token=eq.${urlEncode(oldToken)}",
            accessToken = session.accessToken,
            jsonBody = payload.toString(),
        )
    }

    private fun isUniqueTokenConflict(res: RestResponse): Boolean =
        res.statusCode == 409 || res.body.contains("\"23505\"")

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}

object DeviceSyncCoordinator {
    private val executor = Executors.newSingleThreadExecutor()

    fun createRepository(context: Context): SupabaseDeviceRepository =
        SupabaseDeviceRepository(
            supabaseUrl = BuildConfig.SUPABASE_URL,
            supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY,
            stateStore = SharedPrefsDeviceStateStore(context),
        )

    fun syncTokenAsync(context: Context, token: String) {
        val appContext = context.applicationContext
        executor.execute {
            runCatching {
                createRepository(appContext).registerTokenForCurrentUser(token)
            }.onFailure { err ->
                Log.w(TAG, "Device token sync skipped/failed: ${err.javaClass.simpleName}")
            }
        }
    }

    fun recordDeliveryReceiptAsync(context: Context, idempotencyKey: String) {
        val appContext = context.applicationContext
        executor.execute {
            runCatching {
                createRepository(appContext).recordDeliveryReceipt(idempotencyKey)
            }.onFailure { err ->
                Log.w(TAG, "Delivery receipt sync failed: ${err.javaClass.simpleName}")
            }
        }
    }

    private const val TAG = "DeviceSyncCoordinator"
}
