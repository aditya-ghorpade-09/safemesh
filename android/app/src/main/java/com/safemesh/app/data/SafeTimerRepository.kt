package com.safemesh.app.data

import com.safemesh.app.BuildConfig
import com.safemesh.app.location.CapturedSosLocation
import org.json.JSONObject

/**
 * Authenticated client for SafeMesh's deployed `manage-safe-timer` Edge Function.
 * Never persists, logs, or retries Safety PINs, and never fabricates GPS coordinates
 * or incident creation responses.
 */
class SafeTimerRepository(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
    private val transport: SupabaseRestTransport = HttpSupabaseRestTransport(supabaseUrl, supabaseAnonKey),
    private val accessTokenProvider: () -> String?,
    private val pinStatusChecker: () -> PinStatusFetchResult,
    private val stateStore: SafeTimerStateStore? = null,
    private val clockMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    fun checkPinPrerequisite(): SafeTimerPinPrerequisite =
        when (val res = pinStatusChecker()) {
            is PinStatusFetchResult.Loaded -> {
                if (res.status.hasSafetyPin) {
                    SafeTimerPinPrerequisite.Ready
                } else {
                    SafeTimerPinPrerequisite.PinNotConfigured
                }
            }
            is PinStatusFetchResult.Failed -> SafeTimerPinPrerequisite.CheckFailed(res.message)
        }

    fun startTimer(
        durationSeconds: Int,
        location: CapturedSosLocation? = null,
    ): SafeTimerResult<SafeTimerResponse> {
        if (durationSeconds <= 0) {
            return SafeTimerResult.Failure(
                SafeTimerError(
                    code = SafeTimerErrorCode.VALIDATION_ERROR,
                    message = "Duration must be a positive number of seconds.",
                ),
            )
        }

        val payload = JSONObject().apply {
            put("action", "start")
            put("duration_seconds", durationSeconds)
            appendOptionalLocation(location)
        }
        return executeTimerAction("start", payload, networkErrorMessage = "Network error while starting Safe Timer.")
    }

    fun extendTimer(
        timerId: String,
        extraSeconds: Int,
        location: CapturedSosLocation? = null,
    ): SafeTimerResult<SafeTimerResponse> {
        val trimmedId = timerId.trim()
        if (trimmedId.isEmpty()) {
            return validationFailure("Valid timer ID is required.")
        }
        if (extraSeconds <= 0) {
            return validationFailure("Extension duration must be a positive number of seconds.")
        }

        val payload = JSONObject().apply {
            put("action", "extend")
            put("timer_id", trimmedId)
            put("extra_seconds", extraSeconds)
            appendOptionalLocation(location)
        }
        return executeTimerAction("extend", payload, networkErrorMessage = "Network error while extending Safe Timer.")
    }

    fun enterExpiryPending(timerId: String): SafeTimerResult<SafeTimerResponse> {
        val trimmedId = timerId.trim()
        if (trimmedId.isEmpty()) {
            return validationFailure("Valid timer ID is required.")
        }

        val payload = JSONObject().apply {
            put("action", "enter_expiry_pending")
            put("timer_id", trimmedId)
        }
        return executeTimerAction(
            action = "enter_expiry_pending",
            payload = payload,
            networkErrorMessage = "Network error while entering Safe Timer PIN window.",
        )
    }

    /**
     * Submits a single non-retried PIN cancellation attempt against `manage-safe-timer`.
     * Never caches, logs, or retries the supplied PIN.
     */
    fun cancelTimer(timerId: String, pin: String): SafeTimerResult<SafeTimerResponse> {
        val trimmedId = timerId.trim()
        val trimmedPin = pin.trim()
        if (trimmedId.isEmpty()) {
            return validationFailure("Valid timer ID is required.")
        }
        if (!PIN_REGEX.matches(trimmedPin)) {
            return validationFailure("Safety PIN must be 4 to 6 digits.")
        }

        val payload = JSONObject().apply {
            put("action", "cancel")
            put("timer_id", trimmedId)
            put("pin", trimmedPin)
        }
        return executeTimerAction(
            action = "cancel",
            payload = payload,
            networkErrorMessage = "Network error while verifying Safety PIN.",
        )
    }

    fun triggerTimer(timerId: String): SafeTimerResult<SafeTimerResponse> {
        val trimmedId = timerId.trim()
        if (trimmedId.isEmpty()) {
            return validationFailure("Valid timer ID is required.")
        }

        val payload = JSONObject().apply {
            put("action", "trigger")
            put("timer_id", trimmedId)
        }
        return executeTimerAction(
            action = "trigger",
            payload = payload,
            networkErrorMessage = "Network error while triggering Safe Timer.",
        )
    }

    fun reconcile(): SafeTimerResult<SafeTimerReconcileResult> {
        if (isConfigMissing()) {
            return SafeTimerResult.Failure(
                SafeTimerError(
                    code = SafeTimerErrorCode.MISSING_CONFIG,
                    message = "Supabase configuration missing in android/local.properties.",
                ),
            )
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return SafeTimerResult.Failure(
                SafeTimerError(
                    code = SafeTimerErrorCode.UNAUTHENTICATED,
                    message = "Authentication required to reconcile Safe Timer.",
                ),
            )
        }

        val payload = JSONObject().apply { put("action", "reconcile") }
        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = EDGE_FUNCTION_PATH,
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return SafeTimerResult.Failure(
                SafeTimerError(
                    code = SafeTimerErrorCode.NETWORK_ERROR,
                    message = "Network error while reconciling Safe Timer state.",
                ),
            )
        }

        val root = runCatching { JSONObject(res.body) }.getOrNull()
        if (res.statusCode !in 200..299 || root == null) {
            return SafeTimerResult.Failure(mapHttpFailure(res, root))
        }

        val localNowMs = clockMsProvider()
        val serverNow = root.optString("server_now", "").trim()
        val offsetMs = SafeTimerClock.computeClockOffsetMs(serverNow, localNowMs)
            ?: stateStore?.getTimerState()?.serverClockOffsetMs
            ?: 0L

        val openTimer = parseTimer(root.optJSONObject("open_timer"))
        val latestTimer = parseTimer(root.optJSONObject("latest_timer"))
        val activeIncident = parseIncidentJson(root.optJSONObject("active_incident"))
        val conflict = parseConflict(root) ?: SafeTimerIncidentConflict(
            activeIncidentConflict = false,
            historicalIncidentConflict = false,
        )

        if (openTimer != null) {
            stateStore?.saveTimerState(
                PersistedSafeTimerState(
                    timerId = openTimer.id,
                    status = openTimer.status,
                    expiresAt = openTimer.expiresAt,
                    pinWindowExpiresAt = openTimer.pinWindowExpiresAt,
                    serverClockOffsetMs = offsetMs,
                    pendingAction = null,
                ),
            )
        } else {
            stateStore?.clearTimerState()
        }

        return SafeTimerResult.Success(
            SafeTimerReconcileResult(
                serverNow = serverNow,
                serverClockOffsetMs = offsetMs,
                recovered = root.optBoolean("recovered", false),
                conflict = conflict,
                openTimer = openTimer,
                latestTimer = latestTimer,
                activeIncident = activeIncident,
            ),
        )
    }

    private fun executeTimerAction(
        action: String,
        payload: JSONObject,
        networkErrorMessage: String,
    ): SafeTimerResult<SafeTimerResponse> {
        if (isConfigMissing()) {
            return SafeTimerResult.Failure(
                SafeTimerError(
                    code = SafeTimerErrorCode.MISSING_CONFIG,
                    message = "Supabase configuration missing in android/local.properties.",
                ),
            )
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return SafeTimerResult.Failure(
                SafeTimerError(
                    code = SafeTimerErrorCode.UNAUTHENTICATED,
                    message = "Authentication required for Safe Timer.",
                ),
            )
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = EDGE_FUNCTION_PATH,
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return SafeTimerResult.Failure(
                SafeTimerError(
                    code = SafeTimerErrorCode.NETWORK_ERROR,
                    message = networkErrorMessage,
                ),
            )
        }

        val root = runCatching { JSONObject(res.body) }.getOrNull()
        val localNowMs = clockMsProvider()
        val serverNow = root?.optString("server_now", "")?.trim()?.takeIf { it.isNotEmpty() }
        val computedOffset = SafeTimerClock.computeClockOffsetMs(serverNow, localNowMs)
        val parsedTimer = parseTimer(root?.optJSONObject("timer"))

        if (res.statusCode !in 200..299 || root == null) {
            if (parsedTimer != null) {
                persistTimerMetadata(parsedTimer, computedOffset)
            }
            return SafeTimerResult.Failure(
                mapHttpFailure(
                    res = res,
                    root = root,
                    serverNow = serverNow,
                    serverClockOffsetMs = computedOffset,
                    timer = parsedTimer,
                ),
            )
        }

        // Preserve exact server truth: `incident` remains null when backend returned null (e.g. conflict)
        val parsedIncident = parseIncidentJson(root.optJSONObject("incident"))
        val conflict = parseConflict(root)
        val effectiveOffset = computedOffset ?: stateStore?.getTimerState()?.serverClockOffsetMs

        if (parsedTimer != null) {
            persistTimerMetadata(parsedTimer, effectiveOffset)
        }

        return SafeTimerResult.Success(
            SafeTimerResponse(
                action = action,
                serverNow = serverNow,
                serverClockOffsetMs = effectiveOffset,
                timer = parsedTimer,
                incident = parsedIncident,
                cancelled = root.optBoolean("cancelled", false),
                triggered = root.optBoolean("triggered", false),
                enteredExpiryPending = root.optBoolean("entered_expiry_pending", false),
                pinValid = if (root.has("pin_valid") && !root.isNull("pin_valid")) {
                    root.optBoolean("pin_valid")
                } else {
                    null
                },
                duplicatePrevented = root.optBoolean("duplicate_prevented", false),
                recovered = root.optBoolean("recovered", false),
                notifiedGuardianCount = root.optInt("notified_guardian_count", 0),
                queuedPushCount = root.optInt("queued_push_count", 0),
                conflict = conflict,
            ),
        )
    }

    private fun persistTimerMetadata(timer: SafeTimer, offsetMs: Long?) {
        val store = stateStore ?: return
        val resolvedOffset = offsetMs ?: store.getTimerState()?.serverClockOffsetMs ?: 0L
        store.saveTimerState(
            PersistedSafeTimerState(
                timerId = timer.id,
                status = timer.status,
                expiresAt = timer.expiresAt,
                pinWindowExpiresAt = timer.pinWindowExpiresAt,
                serverClockOffsetMs = resolvedOffset,
                pendingAction = null,
            ),
        )
    }

    private fun mapHttpFailure(
        res: RestResponse,
        root: JSONObject?,
        serverNow: String? = root?.optString("server_now", "")?.trim()?.takeIf { it.isNotEmpty() },
        serverClockOffsetMs: Long? = null,
        timer: SafeTimer? = null,
    ): SafeTimerError {
        val errorMsg = root?.optString("error", "")?.trim().orEmpty()
            .ifEmpty { "Safe Timer request failed (HTTP ${res.statusCode})." }

        val code = when (res.statusCode) {
            401 -> SafeTimerErrorCode.UNAUTHENTICATED
            403 -> SafeTimerErrorCode.INCORRECT_PIN
            404 -> SafeTimerErrorCode.NOT_FOUND
            409 -> SafeTimerErrorCode.STATE_CONFLICT
            429 -> SafeTimerErrorCode.RATE_LIMITED
            400 -> if (errorMsg.contains("not configured", ignoreCase = true)) {
                SafeTimerErrorCode.PIN_NOT_CONFIGURED
            } else {
                SafeTimerErrorCode.VALIDATION_ERROR
            }
            in 500..599 -> SafeTimerErrorCode.SERVER_ERROR
            else -> SafeTimerErrorCode.SERVER_ERROR
        }

        val remainingAttempts = if (root != null && root.has("remaining_attempts") && !root.isNull("remaining_attempts")) {
            root.optInt("remaining_attempts")
        } else {
            null
        }
        val lockedUntil = root?.optString("locked_until", "")?.trim()?.takeIf { it.isNotEmpty() }

        return SafeTimerError(
            code = code,
            message = if (res.statusCode == 401 && errorMsg.startsWith("Safe Timer request failed")) {
                "Session expired. Please sign in again."
            } else {
                errorMsg
            },
            httpStatus = res.statusCode,
            remainingAttempts = remainingAttempts,
            lockedUntil = lockedUntil,
            serverNow = serverNow,
            serverClockOffsetMs = serverClockOffsetMs,
            timer = timer,
        )
    }

    private fun JSONObject.appendOptionalLocation(location: CapturedSosLocation?) {
        if (location == null) return
        val lat = location.latitude
        val lng = location.longitude
        val recordedAt = location.recordedAtIso?.trim()
        val hasValidCoords = location.locationStatus in setOf("live_gps", "last_known") &&
            lat != null &&
            lng != null &&
            lat.isFinite() &&
            lng.isFinite() &&
            lat in -90.0..90.0 &&
            lng in -180.0..180.0 &&
            !recordedAt.isNullOrEmpty()

        if (!hasValidCoords) return

        put("latitude", lat)
        put("longitude", lng)
        val acc = location.accuracyMeters
        if (acc != null && acc.isFinite() && acc >= 0.0) {
            put("accuracy_meters", acc)
        }
        put("recorded_at", recordedAt)
    }

    private fun parseTimer(obj: JSONObject?): SafeTimer? {
        if (obj == null) return null
        val id = obj.optString("id", "").trim()
        val citizenId = obj.optString("citizen_id", "").trim()
        val status = SafeTimerStatus.fromWire(obj.optString("status", ""))
        val expiresAt = obj.optString("expires_at", "").trim()
        if (id.isEmpty() || citizenId.isEmpty() || status == null || expiresAt.isEmpty()) {
            return null
        }

        return SafeTimer(
            id = id,
            citizenId = citizenId,
            status = status,
            durationSeconds = obj.optInt("duration_seconds", 0),
            extensionCount = obj.optInt("extension_count", 0),
            expiresAt = expiresAt,
            pinWindowExpiresAt = obj.optStringOrNull("pin_window_expires_at"),
            lastKnownLatitude = obj.optDoubleOrNull("last_known_latitude"),
            lastKnownLongitude = obj.optDoubleOrNull("last_known_longitude"),
            lastKnownAccuracyMeters = obj.optDoubleOrNull("last_known_accuracy_meters"),
            lastKnownRecordedAt = obj.optStringOrNull("last_known_recorded_at"),
            triggerReason = obj.optStringOrNull("trigger_reason"),
            incidentId = obj.optStringOrNull("incident_id"),
            conflictIncidentId = obj.optStringOrNull("conflict_incident_id"),
            conflictRecordedAt = obj.optStringOrNull("conflict_recorded_at"),
            cancelledAt = obj.optStringOrNull("cancelled_at"),
            triggeredAt = obj.optStringOrNull("triggered_at"),
            createdAt = obj.optStringOrNull("created_at"),
            updatedAt = obj.optStringOrNull("updated_at"),
        )
    }

    private fun parseConflict(root: JSONObject): SafeTimerIncidentConflict? {
        val active = root.optBoolean("active_incident_conflict", false)
        val historical = root.optBoolean("historical_incident_conflict", false)
        val incId = root.optStringOrNull("conflicting_incident_id")
        val incStatus = root.optStringOrNull("conflicting_incident_status")
        val recordedAt = root.optStringOrNull("conflict_recorded_at")
        if (!active && !historical && incId == null) return null
        return SafeTimerIncidentConflict(
            activeIncidentConflict = active,
            historicalIncidentConflict = historical,
            conflictingIncidentId = incId,
            conflictingIncidentStatus = incStatus,
            conflictRecordedAt = recordedAt,
        )
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key, "").trim().takeIf { it.isNotEmpty() }

    private fun JSONObject.optDoubleOrNull(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val v = optDouble(key, Double.NaN)
        return if (v.isFinite()) v else null
    }

    private fun validationFailure(message: String): SafeTimerResult.Failure =
        SafeTimerResult.Failure(
            SafeTimerError(
                code = SafeTimerErrorCode.VALIDATION_ERROR,
                message = message,
            ),
        )

    private fun isConfigMissing(): Boolean =
        supabaseUrl.isBlank() || supabaseAnonKey.isBlank()

    companion object {
        private const val EDGE_FUNCTION_PATH = "/functions/v1/manage-safe-timer"
        private val PIN_REGEX = Regex("^[0-9]{4,6}$")

        fun create(
            authRepository: SupabaseAuthRepository,
            safetyPinRepository: SafetyPinRepository,
            stateStore: SafeTimerStateStore,
        ): SafeTimerRepository = SafeTimerRepository(
            supabaseUrl = BuildConfig.SUPABASE_URL,
            supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY,
            accessTokenProvider = { authRepository.getFreshAccessToken() },
            pinStatusChecker = { safetyPinRepository.fetchOwnPinStatus() },
            stateStore = stateStore,
        )
    }
}
