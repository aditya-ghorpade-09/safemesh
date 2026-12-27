package com.safemesh.app.saferoute

import com.safemesh.app.location.LocationCaptureIssue

data class SafeRouteCoordinate(
    val latitude: Double,
    val longitude: Double,
)

enum class SafeRouteOriginStatus {
    LIVE_GPS,
    LAST_KNOWN,
    PERMISSION_DENIED,
    GPS_DISABLED,
    UNAVAILABLE,
}

data class SafeRouteOrigin(
    val coordinate: SafeRouteCoordinate,
    val accuracyMeters: Double? = null,
    val recordedAtIso: String? = null,
    val status: SafeRouteOriginStatus,
    val statusMessage: String,
)

enum class SafeRoutePlaceCategory {
    SEARCH_RESULT,
    POLICE_STATION,
    HOSPITAL,
}

data class SafeRoutePlace(
    val id: String,
    val name: String,
    val subtitle: String? = null,
    val coordinate: SafeRouteCoordinate,
    val category: SafeRoutePlaceCategory,
    val straightLineDistanceMeters: Double? = null,
)

data class SafeRouteLegStep(
    val instruction: String,
    val streetName: String? = null,
    val distanceMeters: Double,
    val durationSeconds: Double,
)

data class WalkingRoutePlan(
    val origin: SafeRouteCoordinate,
    val destination: SafeRoutePlace,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val geometryPoints: List<SafeRouteCoordinate>,
    val steps: List<SafeRouteLegStep>,
    val providerName: String,
)

sealed class SafeRouteSearchResult {
    data class Success(val places: List<SafeRoutePlace>) : SafeRouteSearchResult()
    data object Empty : SafeRouteSearchResult()
    data class Failed(val message: String) : SafeRouteSearchResult()
}

sealed class SafeRoutePlanResult {
    data class Success(val route: WalkingRoutePlan) : SafeRoutePlanResult()
    data class Unavailable(val message: String) : SafeRoutePlanResult()
    data class Failed(val message: String) : SafeRoutePlanResult()
}

sealed class NearbySafetyPlacesResult {
    data class Loaded(val places: List<SafeRoutePlace>) : NearbySafetyPlacesResult()
    data object Empty : NearbySafetyPlacesResult()
    data class Failed(val message: String) : NearbySafetyPlacesResult()
}

data class SafeRouteUiState(
    val searchQuery: String = "",
    val isSearchingDestinations: Boolean = false,
    val searchResults: List<SafeRoutePlace> = emptyList(),
    val searchNotice: String? = null,
    val searchError: String? = null,
    val isLoadingOrigin: Boolean = false,
    val origin: SafeRouteOrigin? = null,
    val originIssue: LocationCaptureIssue = LocationCaptureIssue.NONE,
    val originErrorMessage: String? = null,
    val hasLocationPermission: Boolean = false,
    val locationPermissionDenied: Boolean = false,
    val isGpsEnabled: Boolean = true,
    val selectedDestination: SafeRoutePlace? = null,
    val isLoadingRoute: Boolean = false,
    val activeRoute: WalkingRoutePlan? = null,
    val routeErrorMessage: String? = null,
    val isLoadingNearbyPlaces: Boolean = false,
    val nearbyPlaces: List<SafeRoutePlace> = emptyList(),
    val nearbyPlacesStatusMessage: String? = null,
    val nearbyPlacesErrorMessage: String? = null,
    val navigationErrorMessage: String? = null,
)
