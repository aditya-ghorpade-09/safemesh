package com.safemesh.app.data

import com.safemesh.app.BuildConfig
import com.safemesh.app.location.CapturedSosLocation
import com.safemesh.app.location.LocationFixSample
import com.safemesh.app.location.SosLocationClassifier
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * Creates a fixed-size daemon [ThreadPoolExecutor] backed by a bounded [ArrayBlockingQueue].
 * Uses [ThreadPoolExecutor.AbortPolicy] so saturation raises [RejectedExecutionException]
 * visibly instead of silently discarding tasks or growing queues without bound.
 */
fun newBoundedDaemonExecutor(
    threadNamePrefix: String,
    workerCount: Int,
    queueCapacity: Int,
): ExecutorService {
    val threadNum = AtomicInteger(1)
    return ThreadPoolExecutor(
        workerCount,
        workerCount,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(queueCapacity),
        { runnable ->
            Thread(runnable, "$threadNamePrefix-${threadNum.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )
}

/**
 * Tracks authentication epochs and active user identity so asynchronous callbacks
 * from a previous session or sign-out window never overwrite live UI state or
 * restart tracking after sign-out or Activity destruction.
 */
class UiCallbackSessionFence {
    private var epoch: Long = 0L
    private var activeUserId: String? = null

    @Synchronized
    fun capture(): Pair<Long, String?> = epoch to activeUserId

    @Synchronized
    fun onSessionSignedIn(userId: String): Long {
        epoch += 1L
        activeUserId = userId.trim().takeIf { it.isNotEmpty() }
        return epoch
    }

    @Synchronized
    fun onSessionCleared(): Long {
        epoch += 1L
        activeUserId = null
        return epoch
    }

    @Synchronized
    fun isValidFor(
        capturedEpoch: Long,
        capturedUserId: String?,
        isActivityDestroyed: Boolean,
    ): Boolean {
        if (isActivityDestroyed) return false
        if (capturedEpoch != epoch) return false
        return capturedUserId != null && activeUserId == capturedUserId
    }

    @Synchronized
    fun isValidPreAuthRequest(
        capturedEpoch: Long,
        isActivityDestroyed: Boolean,
    ): Boolean = !isActivityDestroyed && capturedEpoch == epoch
}

data class SosIncident(
    val id: String,
    val citizenId: String,
    val status: String,
    val triggerSource: String,
    val locationStatus: String,
    val triggeredAt: String,
    val initialLocationRecordedAt: String? = null,
    val initialLatitude: Double? = null,
    val initialLongitude: Double? = null,
)

sealed class ActiveIncidentFetchResult {
    data class Found(val incident: SosIncident) : ActiveIncidentFetchResult()
    data object None : ActiveIncidentFetchResult()
    data class Failed(val message: String) : ActiveIncidentFetchResult()
}

data class SosConfirmationCountdownState(
    val secondsRemaining: Int = DEFAULT_COUNTDOWN_SECONDS,
    val isAwaitingPermission: Boolean = false,
    val hasRequestedPermission: Boolean = false,
    val permissionDeniedNotice: Boolean = false,
    val dispatchTriggered: Boolean = false,
) {
    val canTick: Boolean
        get() = !isAwaitingPermission && !dispatchTriggered && secondsRemaining > 0

    companion object {
        const val DEFAULT_COUNTDOWN_SECONDS = 5
    }
}

/**
 * Pure state reducer for SOS confirmation countdown & location permission flow.
 * Ensures the countdown pauses while a permission dialog is open, resumes without
 * fabricating coordinates or dispatching prematurely on dialog dismissal, and triggers
 * SOS at most once.
 */
object SosConfirmationCountdownReducer {
    fun beginPermissionRequest(state: SosConfirmationCountdownState): SosConfirmationCountdownState =
        state.copy(
            isAwaitingPermission = true,
            hasRequestedPermission = true,
        )

    fun onPermissionResult(
        state: SosConfirmationCountdownState,
        granted: Boolean,
    ): SosConfirmationCountdownState =
        state.copy(
            isAwaitingPermission = false,
            hasRequestedPermission = true,
            permissionDeniedNotice = !granted,
        )

    /**
     * Advances the countdown by one second if not paused and not already dispatched.
     * Returns the next state and whether this tick reached zero and initiated dispatch.
     */
    fun onSecondTick(state: SosConfirmationCountdownState): Pair<SosConfirmationCountdownState, Boolean> {
        if (!state.canTick) return state to false
        val nextSeconds = (state.secondsRemaining - 1).coerceAtLeast(0)
        return if (nextSeconds == 0) {
            state.copy(secondsRemaining = 0, dispatchTriggered = true) to true
        } else {
            state.copy(secondsRemaining = nextSeconds) to false
        }
    }

    fun requestManualDispatchNow(
        state: SosConfirmationCountdownState,
    ): Pair<SosConfirmationCountdownState, Boolean> {
        if (state.dispatchTriggered) return state to false
        return state.copy(dispatchTriggered = true) to true
    }
}

/**
 * Coordinates active-incident state between manual SOS dispatches, PIN cancellations,
 * Safe Timer incident observations, and `onResume` backend refreshes so concurrent or
 * stale refresh responses never overwrite newer mutations or clear state on transient errors.
 */
class ActiveIncidentSyncCoordinator {
    private val refreshInFlight = AtomicBoolean(false)
    private val mutationEpoch = AtomicLong(0L)
    private var currentIncident: SosIncident? = null
    private var currentDispatchResult: SosDispatchResult.Active? = null
    private var mutatingCount = 0

    @Synchronized
    fun snapshot(): Pair<SosIncident?, SosDispatchResult.Active?> =
        currentIncident to currentDispatchResult

    @Synchronized
    fun beginMutation(): Long {
        mutatingCount += 1
        return mutationEpoch.incrementAndGet()
    }

    @Synchronized
    fun endMutationSuccess(
        incident: SosIncident?,
        dispatchResult: SosDispatchResult.Active?,
    ) {
        mutatingCount = (mutatingCount - 1).coerceAtLeast(0)
        mutationEpoch.incrementAndGet()
        currentIncident = incident
        currentDispatchResult = dispatchResult
    }

    @Synchronized
    fun endMutationFailure() {
        mutatingCount = (mutatingCount - 1).coerceAtLeast(0)
        mutationEpoch.incrementAndGet()
    }

    @Synchronized
    fun setFromSessionRestoreOrTimer(
        incident: SosIncident?,
        dispatchResult: SosDispatchResult.Active? = null,
    ) {
        mutationEpoch.incrementAndGet()
        currentIncident = incident
        currentDispatchResult = dispatchResult ?: incident?.let {
            SosDispatchResult.Active(
                incident = it,
                created = false,
                duplicatePrevented = true,
                notifiedGuardianCount = 0,
                queuedPushCount = 0,
                partialFailure = false,
                warnings = emptyList(),
                locationStatusMessage = null,
            )
        }
    }

    @Synchronized
    fun clearOnSignOut() {
        mutatingCount = 0
        mutationEpoch.incrementAndGet()
        currentIncident = null
        currentDispatchResult = null
    }

    /**
     * Runs an active-incident refresh if authenticated, not already mutating, and no other
     * refresh is currently in flight. [runInBackground] must return `true` when enqueued; if
     * it returns `false` or throws, `refreshInFlight` is reset immediately.
     */
    fun refreshIfIdle(
        hasSession: Boolean,
        runInBackground: ((() -> Unit) -> Boolean),
        fetcher: () -> ActiveIncidentFetchResult,
        onApplied: (incident: SosIncident?, dispatchResult: SosDispatchResult.Active?, clearedStale: Boolean) -> Unit,
    ): Boolean {
        if (!hasSession) return false

        val startEpoch: Long
        synchronized(this) {
            if (mutatingCount > 0) return false
            if (!refreshInFlight.compareAndSet(false, true)) return false
            startEpoch = mutationEpoch.get()
        }

        val scheduled = runCatching {
            runInBackground {
                try {
                    val result = fetcher()
                    synchronized(this) {
                        if (mutatingCount > 0 || mutationEpoch.get() != startEpoch) {
                            return@runInBackground
                        }
                        when (result) {
                            is ActiveIncidentFetchResult.Found -> {
                                val updatedIncident = result.incident
                                val existingResult = currentDispatchResult
                                val updatedDispatchResult =
                                    if (existingResult != null && existingResult.incident.id == updatedIncident.id) {
                                        existingResult.copy(incident = updatedIncident)
                                    } else {
                                        SosDispatchResult.Active(
                                            incident = updatedIncident,
                                            created = false,
                                            duplicatePrevented = true,
                                            notifiedGuardianCount = 0,
                                            queuedPushCount = 0,
                                            partialFailure = false,
                                            warnings = emptyList(),
                                            locationStatusMessage = null,
                                        )
                                    }
                                currentIncident = updatedIncident
                                currentDispatchResult = updatedDispatchResult
                                onApplied(updatedIncident, updatedDispatchResult, false)
                            }
                            ActiveIncidentFetchResult.None -> {
                                val hadActive = currentIncident != null || currentDispatchResult != null
                                currentIncident = null
                                currentDispatchResult = null
                                onApplied(null, null, hadActive)
                            }
                            is ActiveIncidentFetchResult.Failed -> {
                                // Preserve existing cached active incident cleanly on network/backend errors.
                            }
                        }
                    }
                } finally {
                    refreshInFlight.set(false)
                }
            }
        }.getOrDefault(false)

        if (!scheduled) {
            refreshInFlight.set(false)
            return false
        }
        return true
    }
}

sealed class SosDispatchResult {
    data class Active(
        val incident: SosIncident,
        val created: Boolean,
        val duplicatePrevented: Boolean,
        val notifiedGuardianCount: Int,
        val queuedPushCount: Int,
        val partialFailure: Boolean,
        val warnings: List<String>,
        val locationStatusMessage: String?,
    ) : SosDispatchResult()

    data class Failed(val message: String) : SosDispatchResult()
}

sealed class SosCancelResult {
    data class Cancelled(val incident: SosIncident) : SosCancelResult()
    data class PinNotConfigured(val message: String) : SosCancelResult()
    data class IncorrectPin(val message: String, val remainingAttempts: Int) : SosCancelResult()
    data class RateLimited(val message: String, val lockedUntil: String?) : SosCancelResult()
    data class Failed(val message: String) : SosCancelResult()
}

sealed class GuardianResponseCountResult {
    data class Count(val acceptedCount: Int) : GuardianResponseCountResult()
    data class Failed(
        val message: String,
        val isUnauthorized: Boolean = false,
    ) : GuardianResponseCountResult()
}

data class LocationUploadSample(
    val incidentId: String,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double? = null,
    val recordedAtEpochMs: Long,
    val isMock: Boolean = false,
    val speedMps: Double? = null,
    val headingDegrees: Double? = null,
    val batteryLevel: Int? = null,
)

sealed class LocationUploadResult {
    data class Uploaded(
        val locationSource: String,
        val recordedAtIso: String,
    ) : LocationUploadResult()

    data class InvalidSample(val message: String) : LocationUploadResult()
    data class Unauthenticated(val message: String) : LocationUploadResult()
    data class Forbidden(val message: String) : LocationUploadResult()
    data class InactiveIncident(val message: String) : LocationUploadResult()
    data class RateLimited(val message: String) : LocationUploadResult()
    data class TransientError(val message: String, val statusCode: Int? = null) : LocationUploadResult()
    data class Rejected(val message: String, val statusCode: Int) : LocationUploadResult()
}

/**
 * Pure hold-activation helper matching SafeMesh's 1.5-second manual SOS hold rule.
 */
object SosHoldActivationRules {
    const val REQUIRED_HOLD_DURATION_MS = 1_500L

    fun progressFraction(elapsedMs: Long): Float =
        (elapsedMs.coerceIn(0L, REQUIRED_HOLD_DURATION_MS)).toFloat() / REQUIRED_HOLD_DURATION_MS.toFloat()

    fun isHoldCompleted(elapsedMs: Long): Boolean = elapsedMs >= REQUIRED_HOLD_DURATION_MS
}

/**
 * Client for SafeMesh's deployed `dispatch-sos` Edge Function and RLS-protected
 * `public.incidents` active-incident lookup. Uses only user JWT + anon key.
 */
class SosRepository(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
    private val transport: SupabaseRestTransport = HttpSupabaseRestTransport(supabaseUrl, supabaseAnonKey),
    private val accessTokenProvider: () -> String?,
    private val userIdProvider: () -> String?,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    private val dispatchInFlight = AtomicBoolean(false)

    fun fetchActiveIncidentResult(): ActiveIncidentFetchResult {
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty() || isConfigMissing()) {
            return ActiveIncidentFetchResult.Failed("Authentication or configuration unavailable.")
        }

        val encodedUserId = URLEncoder.encode(userId, StandardCharsets.UTF_8.name())
        val res = runCatching {
            transport.request(
                method = "GET",
                pathWithQuery = "/rest/v1/incidents?select=id,citizen_id,status,trigger_source,location_status,triggered_at,initial_location_recorded_at,initial_latitude,initial_longitude&citizen_id=eq.$encodedUserId&status=eq.active&limit=1",
                accessToken = token,
            )
        }.getOrElse {
            return ActiveIncidentFetchResult.Failed("Network error while checking active SOS.")
        }

        if (res.statusCode !in 200..299) {
            return ActiveIncidentFetchResult.Failed(parseErrorMessage(res, "Unable to check active SOS."))
        }

        val rows = runCatching { JSONArray(res.body) }.getOrNull()
            ?: return ActiveIncidentFetchResult.Failed("Invalid active SOS response.")
        if (rows.length() == 0) {
            return ActiveIncidentFetchResult.None
        }

        val incident = parseIncidentJson(rows.optJSONObject(0))
            ?: return ActiveIncidentFetchResult.Failed("Malformed active SOS incident record.")
        return if (incident.status == "active") {
            ActiveIncidentFetchResult.Found(incident)
        } else {
            ActiveIncidentFetchResult.None
        }
    }

    fun fetchActiveIncident(): SosIncident? =
        (fetchActiveIncidentResult() as? ActiveIncidentFetchResult.Found)?.incident

    /**
     * Fetches the count of Community Guardians who have accepted the citizen's SOS incident
     * via the narrowly scoped `get_citizen_accepted_guardian_count` PostgreSQL RPC.
     * Never exposes Guardian IDs, profiles, contacts, or coordinates.
     */
    fun fetchAcceptedGuardianCount(incidentId: String): GuardianResponseCountResult {
        val trimmedId = incidentId.trim()
        if (trimmedId.isEmpty()) {
            return GuardianResponseCountResult.Failed("Incident ID is required.")
        }
        if (isConfigMissing()) {
            return GuardianResponseCountResult.Failed("Supabase configuration missing.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return GuardianResponseCountResult.Failed(
                message = "Authentication required.",
                isUnauthorized = true,
            )
        }

        val payload = JSONObject().apply {
            put("p_incident_id", trimmedId)
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/rest/v1/rpc/get_citizen_accepted_guardian_count",
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return GuardianResponseCountResult.Failed("Network error while checking Guardian responses.")
        }

        if (res.statusCode == 401 || res.statusCode == 403) {
            return GuardianResponseCountResult.Failed(
                message = parsePostgrestErrorMessage(res).ifEmpty { "Not authorized to access Guardian response status." },
                isUnauthorized = true,
            )
        }
        if (res.statusCode !in 200..299) {
            val detail = parsePostgrestErrorMessage(res).ifEmpty { parseErrorMessage(res, "Unable to load Guardian responses.") }
            val unauthorized = detail.contains("not authorized", ignoreCase = true) ||
                detail.contains("authentication required", ignoreCase = true)
            return GuardianResponseCountResult.Failed(
                message = detail,
                isUnauthorized = unauthorized,
            )
        }

        val raw = res.body.trim()
        val parsedCount = raw.toIntOrNull()
        if (parsedCount == null || parsedCount < 0) {
            return GuardianResponseCountResult.Failed("Invalid Guardian response count received from server.")
        }
        return GuardianResponseCountResult.Count(parsedCount)
    }

    fun dispatchManualSos(
        capturedLocation: CapturedSosLocation,
        knownActiveIncident: SosIncident? = null,
    ): SosDispatchResult = dispatchSos(
        capturedLocation = capturedLocation,
        triggerSource = "manual_sos",
        knownActiveIncident = knownActiveIncident,
    )

    fun dispatchSos(
        capturedLocation: CapturedSosLocation,
        triggerSource: String = "manual_sos",
        knownActiveIncident: SosIncident? = null,
    ): SosDispatchResult {
        if (triggerSource !in setOf("manual_sos", "motion_detection")) {
            return SosDispatchResult.Failed("Unsupported SOS trigger source.")
        }
        if (isConfigMissing()) {
            return SosDispatchResult.Failed("Supabase configuration missing in android/local.properties.")
        }

        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return SosDispatchResult.Failed("Authentication required before triggering SOS.")
        }

        if (knownActiveIncident != null && knownActiveIncident.status == "active") {
            return SosDispatchResult.Active(
                incident = knownActiveIncident,
                created = false,
                duplicatePrevented = true,
                notifiedGuardianCount = 0,
                queuedPushCount = 0,
                partialFailure = false,
                warnings = emptyList(),
                locationStatusMessage = "An active SOS incident is already open.",
            )
        }

        if (!dispatchInFlight.compareAndSet(false, true)) {
            return SosDispatchResult.Failed("An SOS dispatch request is already in progress.")
        }

        try {
            val hasCoordinates =
                capturedLocation.locationStatus in setOf("live_gps", "last_known") &&
                    capturedLocation.latitude != null &&
                    capturedLocation.longitude != null &&
                    !capturedLocation.recordedAtIso.isNullOrBlank()

            val effectiveLocationStatus = if (hasCoordinates) capturedLocation.locationStatus else "unavailable"

            val payload = JSONObject().apply {
                put("action", "trigger")
                put("trigger_source", triggerSource)
                put("location_status", effectiveLocationStatus)
                if (hasCoordinates) {
                    put("latitude", capturedLocation.latitude)
                    put("longitude", capturedLocation.longitude)
                    if (capturedLocation.accuracyMeters != null) {
                        put("accuracy_meters", capturedLocation.accuracyMeters)
                    }
                    put("recorded_at", capturedLocation.recordedAtIso)
                }
            }

            val res = runCatching {
                transport.request(
                    method = "POST",
                    pathWithQuery = "/functions/v1/dispatch-sos",
                    accessToken = token,
                    jsonBody = payload.toString(),
                )
            }.getOrElse {
                return SosDispatchResult.Failed("Network error while contacting SOS dispatch service.")
            }

            if (res.statusCode !in 200..299) {
                return SosDispatchResult.Failed(parseErrorMessage(res, "Unable to dispatch SOS."))
            }

            val root = runCatching { JSONObject(res.body) }.getOrNull()
                ?: return SosDispatchResult.Failed("Invalid response from SOS dispatch service.")
            val incident = parseIncidentJson(root.optJSONObject("incident"))
                ?: return SosDispatchResult.Failed("SOS dispatch response omitted incident record.")

            val warningsArr = root.optJSONArray("warnings")
            val warnings = buildList {
                if (warningsArr != null) {
                    for (i in 0 until warningsArr.length()) {
                        val w = warningsArr.optString(i, "").trim()
                        if (w.isNotEmpty()) add(w)
                    }
                }
            }

            return SosDispatchResult.Active(
                incident = incident,
                created = root.optBoolean("created", false),
                duplicatePrevented = root.optBoolean("duplicate_prevented", false),
                notifiedGuardianCount = root.optInt("notified_guardian_count", 0),
                queuedPushCount = root.optInt("queued_push_count", 0),
                partialFailure = root.optBoolean("partial_failure", false),
                warnings = warnings,
                locationStatusMessage = capturedLocation.statusMessage,
            )
        } finally {
            dispatchInFlight.set(false)
        }
    }

    fun cancelActiveSos(incidentId: String, pin: String): SosCancelResult {
        val trimmedId = incidentId.trim()
        val trimmedPin = pin.trim()
        if (!PIN_REGEX.matches(trimmedPin)) {
            return SosCancelResult.Failed("Safety PIN must be 4 to 6 digits.")
        }
        if (isConfigMissing()) {
            return SosCancelResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return SosCancelResult.Failed("Authentication required to cancel SOS.")
        }

        val payload = JSONObject().apply {
            put("action", "cancel")
            put("incident_id", trimmedId)
            put("pin", trimmedPin)
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/functions/v1/dispatch-sos",
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return SosCancelResult.Failed("Network error while verifying PIN and cancelling SOS.")
        }

        val root = runCatching { JSONObject(res.body) }.getOrNull()

        if (res.statusCode in 200..299 && root?.optBoolean("cancelled", false) == true) {
            val updated = parseIncidentJson(root.optJSONObject("incident"))
                ?: return SosCancelResult.Failed("Cancellation confirmed but incident record was missing.")
            return SosCancelResult.Cancelled(updated)
        }

        val errorMsg = parseErrorMessage(res, "Unable to cancel SOS.")
        return when (res.statusCode) {
            400 -> if (errorMsg.contains("not configured", ignoreCase = true)) {
                SosCancelResult.PinNotConfigured(
                    "Safety PIN is not configured for your account yet. Server PIN setup is required before cancelling an SOS.",
                )
            } else {
                SosCancelResult.Failed(errorMsg)
            }
            403 -> SosCancelResult.IncorrectPin(
                message = errorMsg,
                remainingAttempts = root?.optInt("remaining_attempts", 0) ?: 0,
            )
            429 -> SosCancelResult.RateLimited(
                message = errorMsg,
                lockedUntil = root?.optString("locked_until", "")?.takeIf { it.isNotBlank() },
            )
            else -> SosCancelResult.Failed(errorMsg)
        }
    }

    /**
     * Uploads one validated citizen location fix to `POST /rest/v1/location_updates` for an
     * active SOS incident. Never sets `is_initial` or `created_at` and never logs coordinates
     * or credentials.
     */
    fun uploadLocationUpdate(sample: LocationUploadSample): LocationUploadResult {
        val incidentId = sample.incidentId.trim()
        if (incidentId.isEmpty()) {
            return LocationUploadResult.InvalidSample("Active incident ID is required.")
        }

        val nowMs = nowMsProvider()
        val fixSample = LocationFixSample(
            latitude = sample.latitude,
            longitude = sample.longitude,
            accuracyMeters = sample.accuracyMeters,
            recordedAtEpochMs = sample.recordedAtEpochMs,
            isMock = sample.isMock,
        )
        if (!SosLocationClassifier.isValidFix(fixSample, nowMs)) {
            return LocationUploadResult.InvalidSample("Location sample is mock, invalid, out of range, or future-dated.")
        }

        if (isConfigMissing()) {
            return LocationUploadResult.TransientError("Supabase configuration missing in android/local.properties.")
        }

        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return LocationUploadResult.Unauthenticated("Authentication required before sharing SOS location.")
        }

        val ageMs = nowMs - sample.recordedAtEpochMs
        val locationSource = if (ageMs <= SosLocationClassifier.MAX_LIVE_GPS_AGE_MS) {
            "live_gps"
        } else {
            "last_known"
        }
        val recordedAtIso = Instant.ofEpochMilli(sample.recordedAtEpochMs).toString()

        val payload = JSONObject().apply {
            put("incident_id", incidentId)
            put("citizen_id", userId)
            put("location_source", locationSource)
            put("latitude", sample.latitude)
            put("longitude", sample.longitude)
            if (sample.accuracyMeters != null) {
                put("accuracy_meters", sample.accuracyMeters)
            }
            if (sample.speedMps != null && sample.speedMps.isFinite() && sample.speedMps >= 0.0) {
                put("speed_mps", sample.speedMps)
            }
            if (sample.headingDegrees != null &&
                sample.headingDegrees.isFinite() &&
                sample.headingDegrees in 0.0..360.0
            ) {
                put("heading_degrees", sample.headingDegrees)
            }
            if (sample.batteryLevel != null && sample.batteryLevel in 0..100) {
                put("battery_level", sample.batteryLevel)
            }
            put("recorded_at", recordedAtIso)
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/rest/v1/location_updates",
                accessToken = token,
                jsonBody = payload.toString(),
                extraHeaders = mapOf("Prefer" to "return=minimal"),
            )
        }.getOrElse {
            return LocationUploadResult.TransientError("Network error while uploading SOS location.")
        }

        if (res.statusCode in 200..299) {
            return LocationUploadResult.Uploaded(
                locationSource = locationSource,
                recordedAtIso = recordedAtIso,
            )
        }

        if (res.statusCode == 401) {
            return LocationUploadResult.Unauthenticated("Session expired or unauthorized.")
        }

        if (res.statusCode in 500..599) {
            return LocationUploadResult.TransientError(
                message = "Location upload service temporarily unavailable.",
                statusCode = res.statusCode,
            )
        }

        val backendMsg = parsePostgrestErrorMessage(res)
        if (backendMsg.contains("only accepted while incident is active", ignoreCase = true) ||
            backendMsg.contains("not found", ignoreCase = true)
        ) {
            return LocationUploadResult.InactiveIncident("SOS incident is no longer active.")
        }
        if (res.statusCode == 429 || backendMsg.contains("rate limit exceeded", ignoreCase = true)) {
            return LocationUploadResult.RateLimited("Location update rate limit reached.")
        }
        if (res.statusCode == 403) {
            return LocationUploadResult.Forbidden("Location update rejected by access policy.")
        }

        return LocationUploadResult.Rejected(
            message = backendMsg.ifEmpty { "Unable to upload SOS location (HTTP ${res.statusCode})." },
            statusCode = res.statusCode,
        )
    }

    private fun parseErrorMessage(res: RestResponse, fallback: String): String {
        val parsed = runCatching { JSONObject(res.body) }.getOrNull()
        val msg = parsed?.optString("error", "")?.trim().orEmpty()
        return msg.ifEmpty { "$fallback (HTTP ${res.statusCode})" }
    }

    private fun parsePostgrestErrorMessage(res: RestResponse): String {
        val parsed = runCatching { JSONObject(res.body) }.getOrNull() ?: return ""
        return parsed.optString("message", "").trim()
            .ifEmpty { parsed.optString("error", "").trim() }
    }

    private fun isConfigMissing(): Boolean =
        supabaseUrl.isBlank() || supabaseAnonKey.isBlank()

    companion object {
        private val PIN_REGEX = Regex("^[0-9]{4,6}$")

        fun create(authRepository: SupabaseAuthRepository, stateStore: DeviceStateStore): SosRepository =
            SosRepository(
                supabaseUrl = BuildConfig.SUPABASE_URL,
                supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY,
                accessTokenProvider = { authRepository.getFreshAccessToken() },
                userIdProvider = { stateStore.getAuthSession()?.userId },
            )
    }
}

internal fun parseIncidentJson(obj: JSONObject?): SosIncident? {
    if (obj == null) return null
    val id = obj.optString("id", "").trim()
    val citizenId = obj.optString("citizen_id", "").trim()
    val status = obj.optString("status", "").trim()
    val triggerSource = obj.optString("trigger_source", "").trim()
    val locationStatus = obj.optString("location_status", "").trim()
    val triggeredAt = obj.optString("triggered_at", "").trim()
    val initialLocationRecordedAt = obj.optString("initial_location_recorded_at", "")
        .trim()
        .takeIf { it.isNotEmpty() }
    val initialLatitude = if (obj.has("initial_latitude") && !obj.isNull("initial_latitude")) {
        obj.optDouble("initial_latitude").takeIf { it.isFinite() }
    } else {
        null
    }
    val initialLongitude = if (obj.has("initial_longitude") && !obj.isNull("initial_longitude")) {
        obj.optDouble("initial_longitude").takeIf { it.isFinite() }
    } else {
        null
    }
    if (id.isEmpty() || status.isEmpty()) return null
    return SosIncident(
        id = id,
        citizenId = citizenId,
        status = status,
        triggerSource = triggerSource,
        locationStatus = locationStatus,
        triggeredAt = triggeredAt,
        initialLocationRecordedAt = initialLocationRecordedAt,
        initialLatitude = initialLatitude,
        initialLongitude = initialLongitude,
    )
}
