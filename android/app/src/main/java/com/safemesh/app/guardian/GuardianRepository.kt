package com.safemesh.app.guardian

import com.safemesh.app.BuildConfig
import com.safemesh.app.data.CitizenProfile
import com.safemesh.app.data.DeviceStateStore
import com.safemesh.app.data.HttpSupabaseRestTransport
import com.safemesh.app.data.ProfileContactsRepository
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SupabaseAuthRepository
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.location.LocationFixSample
import com.safemesh.app.location.SosLocationClassifier
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/**
 * Authenticated repository for SafeMesh V1 Guardian Mode:
 * - Updates `is_guardian_mode_enabled` and `guardian_availability` on `public.profiles`
 *   (which clears `guardian_discovery_locations` via DB trigger when disabled/unavailable).
 * - Sends isolated discovery coordinates to `POST /functions/v1/update-guardian-location`.
 */
class GuardianRepository(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
    private val transport: SupabaseRestTransport = HttpSupabaseRestTransport(supabaseUrl, supabaseAnonKey),
    private val accessTokenProvider: () -> String?,
    private val userIdProvider: () -> String?,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    fun updateGuardianProfileStatus(
        enabled: Boolean,
        availability: String,
    ): GuardianProfileUpdateResult {
        if (isConfigMissing()) {
            return GuardianProfileUpdateResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return GuardianProfileUpdateResult.Failed(
                message = "Session unavailable. Please sign in again.",
                isUnauthenticated = true,
            )
        }

        // Enforce chk_profiles_guardian_availability locally as well.
        val effectiveAvailability = if (!enabled) {
            GuardianModeUiState.AVAILABILITY_UNAVAILABLE
        } else if (availability == GuardianModeUiState.AVAILABILITY_AVAILABLE) {
            GuardianModeUiState.AVAILABILITY_AVAILABLE
        } else {
            GuardianModeUiState.AVAILABILITY_UNAVAILABLE
        }

        val payload = JSONObject().apply {
            put("is_guardian_mode_enabled", enabled)
            put("guardian_availability", effectiveAvailability)
        }

        val encodedId = URLEncoder.encode(userId, StandardCharsets.UTF_8.name())
        val res = runCatching {
            transport.request(
                method = "PATCH",
                pathWithQuery = "/rest/v1/profiles?id=eq.$encodedId&select=${ProfileContactsRepository.SAFE_PROFILE_SELECT}",
                accessToken = token,
                jsonBody = payload.toString(),
                extraHeaders = mapOf("Prefer" to "return=representation"),
            )
        }.getOrElse {
            return GuardianProfileUpdateResult.Failed("Network error while updating Guardian Mode status.")
        }

        if (res.statusCode == 401) {
            return GuardianProfileUpdateResult.Failed(
                message = "Session expired. Please sign in again.",
                isUnauthenticated = true,
            )
        }
        if (res.statusCode !in 200..299) {
            return GuardianProfileUpdateResult.Failed(parseErrorMessage(res, "Unable to update Guardian Mode status."))
        }

        val arr = runCatching { JSONArray(res.body) }.getOrNull()
        val profile = arr?.takeIf { it.length() > 0 }?.let { parseProfileJson(it.optJSONObject(0)) }
            ?: return GuardianProfileUpdateResult.Failed("Guardian status updated, but server response could not be parsed.")

        return GuardianProfileUpdateResult.Updated(profile)
    }

    fun updateGuardianDiscoveryLocation(
        sample: GuardianLocationSample,
    ): GuardianLocationUploadResult {
        val nowMs = nowMsProvider()
        val fixSample = LocationFixSample(
            latitude = sample.latitude,
            longitude = sample.longitude,
            accuracyMeters = sample.accuracyMeters,
            recordedAtEpochMs = sample.recordedAtEpochMs,
            isMock = sample.isMock,
        )
        if (!SosLocationClassifier.isValidFix(fixSample, nowMs)) {
            return GuardianLocationUploadResult.InvalidSample(
                "Location fix is mock, invalid, out of bounds, or future-dated.",
            )
        }
        val ageMs = nowMs - sample.recordedAtEpochMs
        if (ageMs > MAX_GUARDIAN_FIX_AGE_MS) {
            return GuardianLocationUploadResult.InvalidSample(
                "Location fix is too old for Guardian discovery.",
            )
        }

        if (isConfigMissing()) {
            return GuardianLocationUploadResult.TransientError("Supabase configuration missing.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return GuardianLocationUploadResult.Unauthenticated("Authentication required to update Guardian location.")
        }

        val recordedIso = Instant.ofEpochMilli(sample.recordedAtEpochMs).toString()
        val payload = JSONObject().apply {
            put("latitude", sample.latitude)
            put("longitude", sample.longitude)
            if (sample.accuracyMeters != null) {
                put("accuracy_meters", sample.accuracyMeters)
            }
            put("recorded_at", recordedIso)
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/functions/v1/update-guardian-location",
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return GuardianLocationUploadResult.TransientError("Network error while sending Guardian location.")
        }

        if (res.statusCode in 200..299) {
            val updated = runCatching { JSONObject(res.body).optBoolean("updated", true) }.getOrDefault(true)
            return if (updated) {
                GuardianLocationUploadResult.Uploaded(recordedIso)
            } else {
                GuardianLocationUploadResult.Rejected("Guardian location update was not confirmed.")
            }
        }

        val msg = parseErrorMessage(res, "Unable to update Guardian location.")
        return when {
            res.statusCode == 401 -> GuardianLocationUploadResult.Unauthenticated("Session expired or unauthorized.")
            res.statusCode == 403 -> GuardianLocationUploadResult.NotAvailable(msg)
            res.statusCode in 500..599 -> GuardianLocationUploadResult.TransientError(msg)
            else -> GuardianLocationUploadResult.Rejected(msg)
        }
    }

    fun fetchOwnAssignments(): GuardianAssignmentsLoadResult {
        if (isConfigMissing()) {
            return GuardianAssignmentsLoadResult.Failed("Supabase configuration missing.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return GuardianAssignmentsLoadResult.Failed("Authentication required to load Guardian assignments.")
        }

        val encodedUserId = URLEncoder.encode(userId, StandardCharsets.UTF_8.name())
        val res = runCatching {
            transport.request(
                method = "GET",
                pathWithQuery = "/rest/v1/guardian_assignments?select=$ASSIGNMENT_SELECT&guardian_id=eq.$encodedUserId&order=notified_at.desc&limit=20",
                accessToken = token,
            )
        }.getOrElse {
            return GuardianAssignmentsLoadResult.Failed("Network error while loading SOS assignments.")
        }

        if (res.statusCode == 401) {
            return GuardianAssignmentsLoadResult.Failed("Session expired. Please sign in again.")
        }
        if (res.statusCode !in 200..299) {
            return GuardianAssignmentsLoadResult.Failed(parseErrorMessage(res, "Unable to load SOS assignments."))
        }

        val arr = runCatching { JSONArray(res.body) }.getOrNull()
            ?: return GuardianAssignmentsLoadResult.Failed("Invalid Guardian assignments response.")

        val items = buildList {
            for (i in 0 until arr.length()) {
                parseAssignmentJson(arr.optJSONObject(i))?.let { add(it) }
            }
        }
        return GuardianAssignmentsLoadResult.Loaded(items)
    }

    fun respondToAssignment(
        incidentId: String,
        decision: String,
        rejectionReason: String? = null,
        acknowledgeConcurrent: Boolean = false,
    ): GuardianAssignmentActionResult {
        val trimmedIncidentId = incidentId.trim()
        if (trimmedIncidentId.isEmpty()) {
            return GuardianAssignmentActionResult.Failed("Incident ID is required.")
        }
        if (decision != "accepted" && decision != "rejected") {
            return GuardianAssignmentActionResult.Failed("Unsupported Guardian assignment decision.")
        }
        if (isConfigMissing()) {
            return GuardianAssignmentActionResult.Failed("Supabase configuration missing.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return GuardianAssignmentActionResult.Failed("Authentication required to respond to assignment.")
        }

        val trimmedReason = rejectionReason?.trim()?.takeIf { it.isNotEmpty() }
        val payload = JSONObject().apply {
            put("p_incident_id", trimmedIncidentId)
            put("p_decision", decision)
            put("p_rejection_reason", trimmedReason ?: JSONObject.NULL)
            put("p_acknowledge_concurrent", acknowledgeConcurrent)
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/rest/v1/rpc/respond_to_guardian_assignment",
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return GuardianAssignmentActionResult.Failed("Network error while responding to assignment.")
        }

        if (res.statusCode == 401) {
            return GuardianAssignmentActionResult.Failed("Session expired. Please sign in again.")
        }
        if (res.statusCode !in 200..299) {
            return GuardianAssignmentActionResult.Failed(
                parseErrorMessage(res, "Unable to respond to Guardian assignment."),
            )
        }

        val obj = runCatching { JSONObject(res.body) }.getOrNull()
            ?: return GuardianAssignmentActionResult.Failed("Invalid response from assignment service.")

        if (decision == "accepted") {
            if (obj.optBoolean("warning_required", false)) {
                return GuardianAssignmentActionResult.ConcurrentWarningRequired(
                    concurrentActiveCount = obj.optInt("concurrent_active_incidents", 1).coerceAtLeast(1),
                )
            }
            if (obj.optBoolean("accepted", false)) {
                return GuardianAssignmentActionResult.Accepted(
                    withConcurrentWarning = obj.optBoolean("accepted_with_concurrent_warning", false),
                )
            }
            return GuardianAssignmentActionResult.Failed("Assignment acceptance was not confirmed.")
        }

        return if (obj.optBoolean("rejected", false)) {
            GuardianAssignmentActionResult.Rejected
        } else {
            GuardianAssignmentActionResult.Failed("Assignment rejection was not confirmed.")
        }
    }

    fun withdrawFromAssignment(
        incidentId: String,
        withdrawalReason: String? = null,
    ): GuardianAssignmentActionResult {
        val trimmedIncidentId = incidentId.trim()
        if (trimmedIncidentId.isEmpty()) {
            return GuardianAssignmentActionResult.Failed("Incident ID is required.")
        }
        if (isConfigMissing()) {
            return GuardianAssignmentActionResult.Failed("Supabase configuration missing.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return GuardianAssignmentActionResult.Failed("Authentication required to withdraw from assignment.")
        }

        val trimmedReason = withdrawalReason?.trim()?.takeIf { it.isNotEmpty() }
        val payload = JSONObject().apply {
            put("p_incident_id", trimmedIncidentId)
            put("p_withdrawal_reason", trimmedReason ?: JSONObject.NULL)
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/rest/v1/rpc/withdraw_from_guardian_assignment",
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return GuardianAssignmentActionResult.Failed("Network error while withdrawing from assignment.")
        }

        if (res.statusCode == 401) {
            return GuardianAssignmentActionResult.Failed("Session expired. Please sign in again.")
        }
        if (res.statusCode !in 200..299) {
            return GuardianAssignmentActionResult.Failed(
                parseErrorMessage(res, "Unable to withdraw from Guardian assignment."),
            )
        }

        return GuardianAssignmentActionResult.Withdrawn
    }

    /**
     * Fetches active SOS coordinates for an incident already accepted by this Guardian under RLS.
     */
    fun fetchAcceptedIncidentLocation(incidentId: String): AcceptedIncidentLocationResult {
        val trimmedIncidentId = incidentId.trim()
        if (trimmedIncidentId.isEmpty()) {
            return AcceptedIncidentLocationResult.Failed("Incident ID is required.")
        }
        if (isConfigMissing()) {
            return AcceptedIncidentLocationResult.Failed("Supabase configuration missing.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return AcceptedIncidentLocationResult.Failed("Authentication required.")
        }

        val encodedId = URLEncoder.encode(trimmedIncidentId, StandardCharsets.UTF_8.name())
        val incRes = runCatching {
            transport.request(
                method = "GET",
                pathWithQuery = "/rest/v1/incidents?select=id,status,trigger_source,location_status,initial_latitude,initial_longitude,initial_accuracy_meters,initial_location_recorded_at,triggered_at&id=eq.$encodedId&limit=1",
                accessToken = token,
            )
        }.getOrElse {
            return AcceptedIncidentLocationResult.Failed("Network error while checking active SOS details.")
        }

        if (incRes.statusCode == 401) {
            return AcceptedIncidentLocationResult.Failed("Session expired. Please sign in again.")
        }
        if (incRes.statusCode !in 200..299) {
            return AcceptedIncidentLocationResult.Failed(
                parseErrorMessage(incRes, "Unable to load SOS incident location."),
            )
        }

        val incArr = runCatching { JSONArray(incRes.body) }.getOrNull()
        val incObj = incArr?.takeIf { it.length() > 0 }?.optJSONObject(0)
            ?: return AcceptedIncidentLocationResult.UnavailableOrClosed

        val status = incObj.optString("status", "").trim()
        if (status != "active") {
            return AcceptedIncidentLocationResult.UnavailableOrClosed
        }

        var lat: Double? = if (incObj.has("initial_latitude") && !incObj.isNull("initial_latitude")) {
            incObj.optDouble("initial_latitude").takeIf { it.isFinite() }
        } else {
            null
        }
        var lng: Double? = if (incObj.has("initial_longitude") && !incObj.isNull("initial_longitude")) {
            incObj.optDouble("initial_longitude").takeIf { it.isFinite() }
        } else {
            null
        }
        var acc: Double? = if (incObj.has("initial_accuracy_meters") && !incObj.isNull("initial_accuracy_meters")) {
            incObj.optDouble("initial_accuracy_meters").takeIf { it.isFinite() }
        } else {
            null
        }
        var locSource = incObj.optString("location_status", "unavailable").trim()
        var recordedIso = if (incObj.has("initial_location_recorded_at") && !incObj.isNull("initial_location_recorded_at")) {
            incObj.optString("initial_location_recorded_at", "").trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }

        val locRes = runCatching {
            transport.request(
                method = "GET",
                pathWithQuery = "/rest/v1/location_updates?select=latitude,longitude,accuracy_meters,location_source,recorded_at&incident_id=eq.$encodedId&order=recorded_at.desc&limit=1",
                accessToken = token,
            )
        }.getOrNull()

        if (locRes != null && locRes.statusCode in 200..299) {
            val locObj = runCatching { JSONArray(locRes.body) }.getOrNull()
                ?.takeIf { it.length() > 0 }
                ?.optJSONObject(0)
            if (locObj != null) {
                val streamLat = locObj.optDouble("latitude").takeIf { it.isFinite() }
                val streamLng = locObj.optDouble("longitude").takeIf { it.isFinite() }
                if (streamLat != null && streamLng != null) {
                    lat = streamLat
                    lng = streamLng
                    acc = if (locObj.has("accuracy_meters") && !locObj.isNull("accuracy_meters")) {
                        locObj.optDouble("accuracy_meters").takeIf { it.isFinite() }
                    } else {
                        null
                    }
                    locSource = locObj.optString("location_source", locSource).trim()
                    recordedIso = locObj.optString("recorded_at", "").trim().takeIf { it.isNotEmpty() } ?: recordedIso
                }
            }
        }

        return AcceptedIncidentLocationResult.Found(
            AcceptedIncidentLocation(
                incidentId = incObj.optString("id", trimmedIncidentId).trim(),
                status = status,
                triggerSource = incObj.optString("trigger_source", "").trim(),
                locationStatus = locSource,
                latitude = lat,
                longitude = lng,
                accuracyMeters = acc,
                recordedAtIso = recordedIso,
                triggeredAtIso = incObj.optString("triggered_at", "").trim(),
            ),
        )
    }

    private fun parseAssignmentJson(obj: JSONObject?): GuardianAssignmentItem? {
        if (obj == null) return null
        val id = obj.optString("id", "").trim()
        val incidentId = obj.optString("incident_id", "").trim()
        val guardianId = obj.optString("guardian_id", "").trim()
        val status = GuardianAssignmentStatus.fromWireValue(obj.optString("status", "")) ?: return null
        val notifiedAt = obj.optString("notified_at", "").trim()
        if (id.isEmpty() || incidentId.isEmpty() || guardianId.isEmpty() || notifiedAt.isEmpty()) {
            return null
        }
        fun optStr(k: String): String? =
            if (!obj.has(k) || obj.isNull(k)) null else obj.optString(k, "").trim().takeIf { it.isNotEmpty() }
        val distanceMeters = if (obj.has("distance_meters") && !obj.isNull("distance_meters")) {
            obj.optDouble("distance_meters").takeIf { it.isFinite() }
        } else {
            null
        }
        return GuardianAssignmentItem(
            id = id,
            incidentId = incidentId,
            guardianId = guardianId,
            status = status,
            distanceMeters = distanceMeters,
            acceptedWithConcurrentWarning = obj.optBoolean("accepted_with_concurrent_warning", false),
            notifiedAt = notifiedAt,
            respondedAt = optStr("responded_at"),
            withdrawnAt = optStr("withdrawn_at"),
            expiredAt = optStr("expired_at"),
        )
    }

    private fun parseProfileJson(obj: JSONObject?): CitizenProfile? {
        if (obj == null) return null
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) return null
        fun optStr(k: String): String? =
            if (!obj.has(k) || obj.isNull(k)) null else obj.optString(k, "").trim().takeIf { it.isNotEmpty() }
        return CitizenProfile(
            id = id,
            fullName = obj.optString("full_name", "").trim(),
            phoneNumber = optStr("phone_number"),
            avatarUrl = optStr("avatar_url"),
            emergencyNotes = optStr("emergency_notes"),
            isGuardianModeEnabled = obj.optBoolean("is_guardian_mode_enabled", false),
            guardianAvailability = obj.optString("guardian_availability", "unavailable")
                .trim()
                .ifEmpty { GuardianModeUiState.AVAILABILITY_UNAVAILABLE },
            hasSafetyPin = obj.optBoolean("has_safety_pin", false),
            pinUpdatedAt = optStr("pin_updated_at"),
            createdAt = optStr("created_at"),
            updatedAt = optStr("updated_at"),
        )
    }

    private fun parseErrorMessage(res: RestResponse, fallback: String): String {
        val parsed = runCatching { JSONObject(res.body) }.getOrNull()
        val msg = listOf("error", "message", "hint")
            .firstNotNullOfOfNullable { k ->
                parsed?.optString(k, "")?.trim()?.takeIf { it.isNotEmpty() }
            }
        return msg ?: "$fallback (HTTP ${res.statusCode})"
    }

    private inline fun <T, R : Any> Iterable<T>.firstNotNullOfOfNullable(transform: (T) -> R?): R? {
        for (item in this) {
            val v = transform(item)
            if (v != null) return v
        }
        return null
    }

    private fun isConfigMissing(): Boolean =
        supabaseUrl.isBlank() || supabaseAnonKey.isBlank()

    companion object {
        const val MAX_GUARDIAN_FIX_AGE_MS = 120_000L
        const val ASSIGNMENT_SELECT =
            "id,incident_id,guardian_id,status,distance_meters,accepted_with_concurrent_warning,notified_at,responded_at,withdrawn_at,expired_at"

        fun create(authRepository: SupabaseAuthRepository, stateStore: DeviceStateStore): GuardianRepository =
            GuardianRepository(
                supabaseUrl = BuildConfig.SUPABASE_URL,
                supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY,
                accessTokenProvider = { authRepository.getFreshAccessToken() },
                userIdProvider = { stateStore.getAuthSession()?.userId },
            )
    }
}
