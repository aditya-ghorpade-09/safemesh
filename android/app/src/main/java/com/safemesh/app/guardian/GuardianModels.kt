package com.safemesh.app.guardian

import com.safemesh.app.data.CitizenProfile
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class GuardianLocationSample(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double? = null,
    val recordedAtEpochMs: Long,
    val isMock: Boolean = false,
)

sealed class GuardianProfileUpdateResult {
    data class Updated(val profile: CitizenProfile) : GuardianProfileUpdateResult()
    data class Failed(val message: String, val isUnauthenticated: Boolean = false) : GuardianProfileUpdateResult()
}

sealed class GuardianLocationUploadResult {
    data class Uploaded(val recordedAtIso: String) : GuardianLocationUploadResult()
    data class InvalidSample(val message: String) : GuardianLocationUploadResult()
    data class Unauthenticated(val message: String) : GuardianLocationUploadResult()
    data class NotAvailable(val message: String) : GuardianLocationUploadResult()
    data class TransientError(val message: String) : GuardianLocationUploadResult()
    data class Rejected(val message: String) : GuardianLocationUploadResult()
}

enum class GuardianSharingStopReason {
    EXPLICIT_STOP,
    GUARDIAN_MODE_DISABLED,
    SIGNED_OUT,
    UNAUTHENTICATED,
    NOT_AVAILABLE_ON_SERVER,
    PERMISSION_REVOKED,
    GPS_DISABLED,
    NO_PROVIDERS,
}

enum class GuardianAssignmentStatus(val wireValue: String) {
    NOTIFIED("notified"),
    ACCEPTED("accepted"),
    REJECTED("rejected"),
    WITHDRAWN("withdrawn"),
    EXPIRED("expired"),
    ;

    companion object {
        fun fromWireValue(raw: String?): GuardianAssignmentStatus? =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase() }
    }
}

data class GuardianAssignmentItem(
    val id: String,
    val incidentId: String,
    val guardianId: String,
    val status: GuardianAssignmentStatus,
    val distanceMeters: Double? = null,
    val acceptedWithConcurrentWarning: Boolean = false,
    val notifiedAt: String,
    val respondedAt: String? = null,
    val withdrawnAt: String? = null,
    val expiredAt: String? = null,
)

data class AcceptedIncidentLocation(
    val incidentId: String,
    val status: String,
    val triggerSource: String,
    val locationStatus: String,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracyMeters: Double? = null,
    val recordedAtIso: String? = null,
    val triggeredAtIso: String,
)

sealed class GuardianAssignmentsLoadResult {
    data class Loaded(val assignments: List<GuardianAssignmentItem>) : GuardianAssignmentsLoadResult()
    data class Failed(val message: String) : GuardianAssignmentsLoadResult()
}

sealed class GuardianAssignmentActionResult {
    data class Accepted(val withConcurrentWarning: Boolean) : GuardianAssignmentActionResult()
    data class ConcurrentWarningRequired(val concurrentActiveCount: Int) : GuardianAssignmentActionResult()
    data object Rejected : GuardianAssignmentActionResult()
    data object Withdrawn : GuardianAssignmentActionResult()
    data class Failed(val message: String) : GuardianAssignmentActionResult()
}

sealed class AcceptedIncidentLocationResult {
    data class Found(val location: AcceptedIncidentLocation) : AcceptedIncidentLocationResult()
    data object UnavailableOrClosed : AcceptedIncidentLocationResult()
    data class Failed(val message: String) : AcceptedIncidentLocationResult()
}

data class GuardianModeUiState(
    val isGuardianModeEnabled: Boolean = false,
    val guardianAvailability: String = AVAILABILITY_UNAVAILABLE,
    val isUpdatingProfile: Boolean = false,
    val isSharingActive: Boolean = false,
    val isUploadingLocation: Boolean = false,
    val hasLocationPermission: Boolean = false,
    val locationPermissionDenied: Boolean = false,
    val isGpsEnabled: Boolean = true,
    val lastUploadedAtIso: String? = null,
    val lastAccuracyMeters: Double? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val assignments: List<GuardianAssignmentItem> = emptyList(),
    val isLoadingAssignments: Boolean = false,
    val respondingIncidentId: String? = null,
    val acceptedIncidentLocations: Map<String, AcceptedIncidentLocation> = emptyMap(),
    val focusedIncidentId: String? = null,
    val pendingConcurrentAcceptIncidentId: String? = null,
    val pendingConcurrentCount: Int = 0,
    val assignmentStatusMessage: String? = null,
    val assignmentErrorMessage: String? = null,
) {
    val isAvailable: Boolean
        get() = isGuardianModeEnabled && guardianAvailability == AVAILABILITY_AVAILABLE

    companion object {
        const val AVAILABILITY_AVAILABLE = "available"
        const val AVAILABILITY_UNAVAILABLE = "unavailable"
    }
}

object GuardianGeoMath {
    private const val EARTH_RADIUS_METERS = 6_371_000.0

    fun distanceMeters(
        lat1: Double,
        lng1: Double,
        lat2: Double,
        lng2: Double,
    ): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val a = sin(dLat / 2.0).pow(2) +
            cos(rLat1) * cos(rLat2) * sin(dLng / 2.0).pow(2)
        return EARTH_RADIUS_METERS * 2.0 * asin(sqrt(minOf(1.0, a)))
    }
}
