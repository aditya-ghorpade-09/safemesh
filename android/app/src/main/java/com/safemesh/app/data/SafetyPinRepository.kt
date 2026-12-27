package com.safemesh.app.data

import com.safemesh.app.BuildConfig
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

data class SafetyPinStatus(
    val hasSafetyPin: Boolean,
    val pinUpdatedAt: String? = null,
)

sealed class PinStatusFetchResult {
    data class Loaded(val status: SafetyPinStatus) : PinStatusFetchResult()
    data class Failed(val message: String) : PinStatusFetchResult()
}

sealed class PinUpdateResult {
    data class Success(val hasSafetyPin: Boolean, val message: String) : PinUpdateResult()
    data class IncorrectCurrentPin(val message: String, val remainingAttempts: Int) : PinUpdateResult()
    data class RateLimited(val message: String, val lockedUntil: String?) : PinUpdateResult()
    data class Failed(val message: String) : PinUpdateResult()
}

/**
 * Pure input validation rules for Safety PIN forms.
 * Note: confirmation checks only local typing consistency for a new PIN;
 * verifying an existing PIN always occurs server-side via `manage-safety-pin`.
 */
object SafetyPinInputValidator {
    private val PIN_REGEX = Regex("^[0-9]{4,6}$")

    fun validateForSetOrChange(
        hasExistingPin: Boolean,
        currentPin: String,
        newPin: String,
        confirmNewPin: String,
    ): String? {
        if (hasExistingPin && !PIN_REGEX.matches(currentPin.trim())) {
            return "Current Safety PIN must be 4 to 6 digits."
        }
        val trimmedNew = newPin.trim()
        if (!PIN_REGEX.matches(trimmedNew)) {
            return "New Safety PIN must be 4 to 6 digits."
        }
        if (trimmedNew != confirmNewPin.trim()) {
            return "New Safety PIN and confirmation do not match."
        }
        return null
    }
}

/**
 * Authenticated client for reading own `safe_profiles.has_safety_pin` under RLS
 * and invoking the deployed `manage-safety-pin` Edge Function.
 * Never persists, logs, or locally verifies any Safety PIN.
 */
class SafetyPinRepository(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
    private val transport: SupabaseRestTransport = HttpSupabaseRestTransport(supabaseUrl, supabaseAnonKey),
    private val accessTokenProvider: () -> String?,
    private val userIdProvider: () -> String?,
) {
    fun fetchOwnPinStatus(): PinStatusFetchResult {
        if (isConfigMissing()) {
            return PinStatusFetchResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return PinStatusFetchResult.Failed("Session unavailable. Please sign in again.")
        }

        val encodedUserId = URLEncoder.encode(userId, StandardCharsets.UTF_8.name())
        val res = runCatching {
            transport.request(
                method = "GET",
                pathWithQuery = "/rest/v1/safe_profiles?select=has_safety_pin,pin_updated_at&id=eq.$encodedUserId&limit=1",
                accessToken = token,
            )
        }.getOrElse {
            return PinStatusFetchResult.Failed("Network error while checking Safety PIN status.")
        }

        if (res.statusCode == 401) {
            return PinStatusFetchResult.Failed("Session expired. Please sign in again.")
        }
        if (res.statusCode !in 200..299) {
            return PinStatusFetchResult.Failed(parseError(res, "Unable to check Safety PIN status."))
        }

        val rows = runCatching { JSONArray(res.body) }.getOrNull()
            ?: return PinStatusFetchResult.Failed("Invalid profile response.")
        if (rows.length() == 0) {
            return PinStatusFetchResult.Failed("Profile not found for current user.")
        }

        val row = rows.getJSONObject(0)
        return PinStatusFetchResult.Loaded(
            SafetyPinStatus(
                hasSafetyPin = row.optBoolean("has_safety_pin", false),
                pinUpdatedAt = row.optString("pin_updated_at", "").trim().takeIf { it.isNotEmpty() },
            ),
        )
    }

    fun setOrUpdateSafetyPin(
        hasExistingPin: Boolean,
        currentPin: String,
        newPin: String,
        confirmNewPin: String,
    ): PinUpdateResult {
        val validationError = SafetyPinInputValidator.validateForSetOrChange(
            hasExistingPin = hasExistingPin,
            currentPin = currentPin,
            newPin = newPin,
            confirmNewPin = confirmNewPin,
        )
        if (validationError != null) {
            return PinUpdateResult.Failed(validationError)
        }
        if (isConfigMissing()) {
            return PinUpdateResult.Failed("Supabase configuration missing in android/local.properties.")
        }

        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return PinUpdateResult.Failed("Session expired. Please sign in again.")
        }

        val payload = JSONObject().apply {
            put("action", "set")
            put("pin", newPin.trim())
            if (hasExistingPin) {
                put("current_pin", currentPin.trim())
            }
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/functions/v1/manage-safety-pin",
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return PinUpdateResult.Failed("Network error while updating Safety PIN.")
        }

        val root = runCatching { JSONObject(res.body) }.getOrNull()
        if (res.statusCode in 200..299 && root?.optBoolean("success", false) == true) {
            val message = if (hasExistingPin) {
                "Safety PIN updated successfully."
            } else {
                "Safety PIN created successfully."
            }
            return PinUpdateResult.Success(
                hasSafetyPin = root.optBoolean("has_safety_pin", true),
                message = message,
            )
        }

        val errorMsg = parseError(res, "Unable to update Safety PIN.")
        return when (res.statusCode) {
            401 -> PinUpdateResult.Failed("Session expired. Please sign in again.")
            403 -> PinUpdateResult.IncorrectCurrentPin(
                message = errorMsg,
                remainingAttempts = root?.optInt("remaining_attempts", 0) ?: 0,
            )
            429 -> PinUpdateResult.RateLimited(
                message = errorMsg,
                lockedUntil = root?.optString("locked_until", "")?.takeIf { it.isNotBlank() },
            )
            else -> PinUpdateResult.Failed(errorMsg)
        }
    }

    private fun parseError(res: RestResponse, fallback: String): String {
        val parsed = runCatching { JSONObject(res.body) }.getOrNull()
        val msg = parsed?.optString("error", "")?.trim().orEmpty()
        return msg.ifEmpty { "$fallback (HTTP ${res.statusCode})" }
    }

    private fun isConfigMissing(): Boolean =
        supabaseUrl.isBlank() || supabaseAnonKey.isBlank()

    companion object {
        fun create(authRepository: SupabaseAuthRepository, stateStore: DeviceStateStore): SafetyPinRepository =
            SafetyPinRepository(
                supabaseUrl = BuildConfig.SUPABASE_URL,
                supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY,
                accessTokenProvider = { authRepository.getFreshAccessToken() },
                userIdProvider = { stateStore.getAuthSession()?.userId },
            )
    }
}
