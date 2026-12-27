package com.safemesh.app.safetytoolkit

import com.safemesh.app.location.CapturedSosLocation
import com.safemesh.app.location.LocationCaptureIssue
import java.util.Locale

data class SafetyChecklistItem(
    val id: String,
    val label: String,
    val checked: Boolean = false,
)

data class SafetyTip(
    val id: String,
    val title: String,
    val summary: String,
)

data class EmergencyDialPreset(
    val id: String,
    val label: String,
    val number: String,
)

data class SafetyToolkitUiState(
    val hasLocationPermission: Boolean = false,
    val locationPermissionDenied: Boolean = false,
    val isCapturingLocation: Boolean = false,
    val locationErrorMessage: String? = null,
    val locationStatusMessage: String? = null,
    val pendingShareMessage: String? = null,
    val actionErrorMessage: String? = null,
    val checklist: List<SafetyChecklistItem> = SafetyToolkitContent.defaultChecklist(),
)

sealed class LocationShareMessageResult {
    data class Ready(
        val message: String,
        val mapsUrl: String,
        val isLastKnown: Boolean,
        val recordedAtIso: String?,
    ) : LocationShareMessageResult()

    data class Unavailable(
        val errorMessage: String,
        val issue: LocationCaptureIssue,
    ) : LocationShareMessageResult()
}

object SafetyToolkitContent {
    fun defaultChecklist(): List<SafetyChecklistItem> = listOf(
        SafetyChecklistItem(id = "charge_phone", label = "Keep phone charged."),
        SafetyChecklistItem(id = "update_contacts", label = "Keep emergency contacts updated."),
        SafetyChecklistItem(id = "enable_location", label = "Enable location when travelling."),
        SafetyChecklistItem(id = "inform_someone", label = "Inform someone before travelling alone."),
    )

    fun toggleChecklistItem(
        items: List<SafetyChecklistItem>,
        itemId: String,
    ): List<SafetyChecklistItem> = items.map { item ->
        if (item.id == itemId) item.copy(checked = !item.checked) else item
    }

    fun emergencyDialPresets(): List<EmergencyDialPreset> = listOf(
        EmergencyDialPreset(id = "emergency_112", label = "Emergency Services", number = "112"),
        EmergencyDialPreset(id = "police_100", label = "Police", number = "100"),
        EmergencyDialPreset(id = "ambulance_108", label = "Ambulance", number = "108"),
        EmergencyDialPreset(id = "fire_101", label = "Fire Brigade", number = "101"),
    )

    fun practicalSafetyTips(): List<SafetyTip> = listOf(
        SafetyTip(
            id = "well_lit",
            title = "Stay on visible, populated paths",
            summary = "Prefer lit main roads and active transit stops over shortcuts when walking alone.",
        ),
        SafetyTip(
            id = "public_help",
            title = "Move toward staffed places if uneasy",
            summary = "If you feel followed or unsafe, enter an open store, transit station, or police post.",
        ),
        SafetyTip(
            id = "battery_ready",
            title = "Preserve phone battery",
            summary = "Enable low-power mode early on long trips so calling, location sharing, and SOS stay available.",
        ),
        SafetyTip(
            id = "check_in",
            title = "Share trip plans or use Safe Timer",
            summary = "Let a trusted contact know your route and arrival time, or start a Safe Timer check-in.",
        ),
    )
}

object SafetyToolkitShareFormatter {
    const val EMERGENCY_CALL_NUMBER = "112"

    fun buildGoogleMapsLink(latitude: Double, longitude: Double): String? {
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        return String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", latitude, longitude)
    }

    fun buildLocationShareMessage(
        captured: CapturedSosLocation,
        senderName: String? = null,
    ): LocationShareMessageResult {
        val lat = captured.latitude
        val lon = captured.longitude
        if (lat == null || lon == null ||
            (captured.locationStatus != "live_gps" && captured.locationStatus != "last_known")
        ) {
            return LocationShareMessageResult.Unavailable(
                errorMessage = resolveUnavailableReason(captured),
                issue = captured.issue,
            )
        }

        val mapsUrl = buildGoogleMapsLink(lat, lon)
            ?: return LocationShareMessageResult.Unavailable(
                errorMessage = "Device returned invalid coordinates. Unable to share location.",
                issue = LocationCaptureIssue.UNAVAILABLE,
            )

        val isLastKnown = captured.locationStatus == "last_known"
        val cleanName = senderName?.trim()?.takeIf { it.isNotEmpty() }
        val header = if (cleanName != null) {
            "SafeMesh location update from $cleanName:"
        } else {
            "SafeMesh location update:"
        }
        val freshnessLine = if (isLastKnown) {
            val ts = captured.recordedAtIso?.trim()?.takeIf { it.isNotEmpty() }
            if (ts != null) {
                "Last known device location (recorded $ts):"
            } else {
                "Last known device location:"
            }
        } else {
            "Current GPS location:"
        }

        val message = "$header\n$freshnessLine\n$mapsUrl"
        return LocationShareMessageResult.Ready(
            message = message,
            mapsUrl = mapsUrl,
            isLastKnown = isLastKnown,
            recordedAtIso = captured.recordedAtIso,
        )
    }

    fun sanitizeDialNumber(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val cleaned = trimmed.replace(Regex("[\\s\\-()]+"), "")
        return if (Regex("^\\+?[0-9]{3,15}$").matches(cleaned)) cleaned else null
    }

    private fun resolveUnavailableReason(captured: CapturedSosLocation): String =
        when (captured.issue) {
            LocationCaptureIssue.PERMISSION_DENIED ->
                "Location permission is required to share your coordinates."
            LocationCaptureIssue.GPS_DISABLED ->
                "Device location / GPS is turned off. Turn on location services and retry."
            LocationCaptureIssue.TIMEOUT ->
                "Unable to get a GPS fix right now. Move to an open area and try again."
            LocationCaptureIssue.UNAVAILABLE, LocationCaptureIssue.NONE ->
                captured.statusMessage.ifBlank { "Current location is unavailable." }
        }
}
