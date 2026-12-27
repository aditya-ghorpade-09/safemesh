package com.safemesh.app.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.safemesh.app.location.LocationCaptureIssue
import com.safemesh.app.saferoute.HttpSafeRouteTransport
import com.safemesh.app.saferoute.SafeRouteCoordinate
import com.safemesh.app.saferoute.SafeRouteOriginStatus
import com.safemesh.app.saferoute.SafeRoutePlace
import com.safemesh.app.saferoute.SafeRoutePlaceCategory
import com.safemesh.app.saferoute.SafeRouteRepository
import com.safemesh.app.saferoute.SafeRouteUiState
import com.safemesh.app.saferoute.WalkingRoutePlan
import com.safemesh.app.ui.components.SafeMeshTopBar
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing
import java.io.File
import java.util.Locale
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline

@Composable
fun SafeRouteScreen(
    uiState: SafeRouteUiState,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSearchDestination: () -> Unit,
    onSelectDestination: (SafeRoutePlace) -> Unit,
    onClearDestination: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onRefreshLocation: () -> Unit,
    onRetryRoute: () -> Unit,
    onRefreshNearbyPlaces: () -> Unit,
    onNavigationError: (String) -> Unit,
) {
    val context = LocalContext.current

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SafeMeshColors.MainBackground),
        contentAlignment = Alignment.TopCenter,
    ) {
        val maxContentWidth = if (maxWidth > 600.dp) 560.dp else maxWidth
        Column(
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = SafeMeshSpacing.Xl, vertical = SafeMeshSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Lg),
        ) {
            SafeMeshTopBar(
                title = "Safe Route",
                subtitle = "Walking navigation & nearby help",
                onBack = onBack,
            )

            // Location Permission / GPS / Origin Status Banner
            OriginStatusCard(
                uiState = uiState,
                onRequestLocationPermission = onRequestLocationPermission,
                onOpenLocationSettings = {
                    val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { context.startActivity(intent) }
                },
                onRefreshLocation = onRefreshLocation,
            )

            // Destination Search Card
            Card(
                shape = SafeMeshShapes.CardShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(SafeMeshSpacing.Xl),
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
                ) {
                    Text(
                        text = "Destination Walking Route",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Search a destination using OpenStreetMap data or pick a nearby police station or hospital below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )

                    OutlinedTextField(
                        value = uiState.searchQuery,
                        onValueChange = onQueryChange,
                        label = { Text("Enter street, landmark, or address") },
                        singleLine = true,
                        enabled = !uiState.isSearchingDestinations,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { onSearchDestination() }),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                    ) {
                        Button(
                            onClick = onSearchDestination,
                            enabled = !uiState.isSearchingDestinations && uiState.searchQuery.trim().length >= 2,
                            shape = SafeMeshShapes.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SafeMeshColors.PrimaryBlue,
                                contentColor = SafeMeshColors.White,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            if (uiState.isSearchingDestinations) {
                                CircularProgressIndicator(
                                    color = SafeMeshColors.White,
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text("Search Destination")
                            }
                        }

                        if (uiState.selectedDestination != null || uiState.searchResults.isNotEmpty()) {
                            OutlinedButton(
                                onClick = onClearDestination,
                                shape = SafeMeshShapes.ButtonShape,
                            ) {
                                Text("Clear", color = SafeMeshColors.TextPrimary)
                            }
                        }
                    }

                    if (!uiState.searchError.isNullOrBlank()) {
                        Surface(
                            shape = SafeMeshShapes.ButtonShape,
                            color = SafeMeshColors.ErrorSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = uiState.searchError,
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.ErrorText,
                                modifier = Modifier.padding(SafeMeshSpacing.Md),
                            )
                        }
                    } else if (!uiState.searchNotice.isNullOrBlank()) {
                        Text(
                            text = uiState.searchNotice,
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.TextSecondary,
                        )
                    }

                    if (uiState.searchResults.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm)) {
                            uiState.searchResults.forEach { place ->
                                DestinationCandidateRow(
                                    place = place,
                                    isSelected = uiState.selectedDestination?.id == place.id,
                                    onSelect = { onSelectDestination(place) },
                                )
                            }
                        }
                    }
                }
            }

            // Real Interactive OpenStreetMap Card
            Card(
                shape = SafeMeshShapes.CardShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(SafeMeshSpacing.Lg),
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                ) {
                    Text(
                        text = "Live Walking Map",
                        style = MaterialTheme.typography.titleMedium,
                    )

                    if (uiState.origin != null || uiState.selectedDestination != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(280.dp)
                                .clip(SafeMeshShapes.ButtonShape),
                        ) {
                            SafeRouteOsmMapView(
                                origin = uiState.origin?.coordinate,
                                originLabel = if (uiState.origin?.status == SafeRouteOriginStatus.LAST_KNOWN) {
                                    "Your Last Known Location"
                                } else {
                                    "Your Current GPS Location"
                                },
                                destination = uiState.selectedDestination,
                                route = uiState.activeRoute,
                                nearbyPlaces = uiState.nearbyPlaces,
                            )
                        }
                    } else {
                        Surface(
                            shape = SafeMeshShapes.ButtonShape,
                            color = SafeMeshColors.MainBackground,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp),
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(SafeMeshSpacing.Lg),
                            ) {
                                Text(
                                    text = "Grant location access or search for a destination to view the live OpenStreetMap.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SafeMeshColors.TextSecondary,
                                )
                            }
                        }
                    }

                    Text(
                        text = "Map & place data © OpenStreetMap contributors · Pedestrian route estimates do not score or guarantee safety; remain alert to your surroundings.",
                        style = MaterialTheme.typography.labelSmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }
            }

            // Active Walking Route Summary Card
            if (uiState.selectedDestination != null) {
                WalkingRouteDetailsCard(
                    destination = uiState.selectedDestination,
                    origin = uiState.origin?.coordinate,
                    isLoadingRoute = uiState.isLoadingRoute,
                    activeRoute = uiState.activeRoute,
                    routeErrorMessage = uiState.routeErrorMessage,
                    navigationErrorMessage = uiState.navigationErrorMessage,
                    onRetryRoute = onRetryRoute,
                    onOpenNavigation = {
                        launchExternalWalkingNavigation(
                            context = context,
                            origin = uiState.origin?.coordinate,
                            destination = uiState.selectedDestination,
                            onError = onNavigationError,
                        )
                    },
                )
            }

            // Nearby Police Stations & Hospitals Card
            NearbySafetyPlacesCard(
                uiState = uiState,
                onRefreshNearbyPlaces = onRefreshNearbyPlaces,
                onSelectPlaceAsDestination = onSelectDestination,
            )

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Lg))
        }
    }
}

@Composable
private fun OriginStatusCard(
    uiState: SafeRouteUiState,
    onRequestLocationPermission: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onRefreshLocation: () -> Unit,
) {
    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(
            containerColor = when {
                !uiState.hasLocationPermission || uiState.originIssue == LocationCaptureIssue.GPS_DISABLED ->
                    SafeMeshColors.WarningSurface
                uiState.originErrorMessage != null -> SafeMeshColors.ErrorSurface
                else -> SafeMeshColors.CardSurface
            },
        ),
        border = BorderStroke(
            1.dp,
            when {
                !uiState.hasLocationPermission || uiState.originIssue == LocationCaptureIssue.GPS_DISABLED ->
                    SafeMeshColors.WarningText
                uiState.originErrorMessage != null -> SafeMeshColors.EmergencyRed
                else -> SafeMeshColors.CardBorder
            },
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Starting Location",
                    style = MaterialTheme.typography.titleSmall,
                )
                if (uiState.hasLocationPermission && !uiState.isLoadingOrigin) {
                    TextButton(onClick = onRefreshLocation) {
                        Text("Refresh GPS", color = SafeMeshColors.PrimaryBlue)
                    }
                }
            }

            when {
                !uiState.hasLocationPermission -> {
                    Text(
                        text = if (uiState.locationPermissionDenied) {
                            "Location permission was denied. Safe Route needs device location access to plot walking routes from where you are and look up nearby police stations and hospitals."
                        } else {
                            "Grant location permission so Safe Route can read your current GPS position."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextPrimary,
                    )
                    Button(
                        onClick = onRequestLocationPermission,
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.PrimaryBlue,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Grant Location Permission")
                    }
                }

                uiState.isLoadingOrigin -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            color = SafeMeshColors.PrimaryBlue,
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = "Acquiring current GPS fix...",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                uiState.originIssue == LocationCaptureIssue.GPS_DISABLED -> {
                    Text(
                        text = uiState.originErrorMessage ?: "Device GPS / Location is disabled.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.WarningText,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                    ) {
                        Button(
                            onClick = onOpenLocationSettings,
                            shape = SafeMeshShapes.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SafeMeshColors.PrimaryBlue,
                                contentColor = SafeMeshColors.White,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Location Settings")
                        }
                        OutlinedButton(
                            onClick = onRefreshLocation,
                            shape = SafeMeshShapes.ButtonShape,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Retry", color = SafeMeshColors.TextPrimary)
                        }
                    }
                }

                uiState.origin != null -> {
                    val coord = uiState.origin.coordinate
                    val statusBadgeColor = if (uiState.origin.status == SafeRouteOriginStatus.LIVE_GPS) {
                        SafeMeshColors.SafeGreen
                    } else {
                        SafeMeshColors.WarningText
                    }
                    Text(
                        text = uiState.origin.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = statusBadgeColor,
                    )
                    Text(
                        text = String.format(
                            Locale.US,
                            "Coordinates: %.5f, %.5f",
                            coord.latitude,
                            coord.longitude,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }

                else -> {
                    Text(
                        text = uiState.originErrorMessage ?: "Current GPS location is unavailable.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.ErrorText,
                    )
                    OutlinedButton(
                        onClick = onRefreshLocation,
                        shape = SafeMeshShapes.ButtonShape,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Retry GPS", color = SafeMeshColors.PrimaryBlue)
                    }
                }
            }
        }
    }
}

@Composable
private fun DestinationCandidateRow(
    place: SafeRoutePlace,
    isSelected: Boolean,
    onSelect: () -> Unit,
) {
    Surface(
        shape = SafeMeshShapes.ButtonShape,
        color = if (isSelected) SafeMeshColors.PrimaryBlueSoft else SafeMeshColors.MainBackground,
        border = BorderStroke(1.dp, if (isSelected) SafeMeshColors.PrimaryBlue else SafeMeshColors.CardBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(SafeMeshSpacing.Md),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = SafeMeshSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = place.name,
                    style = MaterialTheme.typography.titleSmall,
                )
                if (!place.subtitle.isNullOrBlank()) {
                    Text(
                        text = place.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                        maxLines = 2,
                    )
                }
                if (place.straightLineDistanceMeters != null) {
                    Text(
                        text = "~${SafeRouteRepository.formatDistance(place.straightLineDistanceMeters)} straight-line",
                        style = MaterialTheme.typography.labelSmall,
                        color = SafeMeshColors.PrimaryBlue,
                    )
                }
            }
            Button(
                onClick = onSelect,
                shape = SafeMeshShapes.ButtonShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SafeMeshColors.PrimaryBlue,
                    contentColor = SafeMeshColors.White,
                ),
            ) {
                Text(if (isSelected) "Selected" else "Route")
            }
        }
    }
}

@Composable
private fun WalkingRouteDetailsCard(
    destination: SafeRoutePlace,
    origin: SafeRouteCoordinate?,
    isLoadingRoute: Boolean,
    activeRoute: WalkingRoutePlan?,
    routeErrorMessage: String?,
    navigationErrorMessage: String?,
    onRetryRoute: () -> Unit,
    onOpenNavigation: () -> Unit,
) {
    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
        border = BorderStroke(1.dp, SafeMeshColors.PrimaryBlue),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Xl),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
        ) {
            Text(
                text = "Selected Destination",
                style = MaterialTheme.typography.labelMedium,
                color = SafeMeshColors.PrimaryBlue,
            )
            Text(
                text = destination.name,
                style = MaterialTheme.typography.titleMedium,
            )
            if (!destination.subtitle.isNullOrBlank()) {
                Text(
                    text = destination.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextSecondary,
                )
            }

            if (isLoadingRoute) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        color = SafeMeshColors.PrimaryBlue,
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        text = "Calculating pedestrian walking route...",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else if (!routeErrorMessage.isNullOrBlank()) {
                Surface(
                    shape = SafeMeshShapes.ButtonShape,
                    color = SafeMeshColors.ErrorSurface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = routeErrorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.ErrorText,
                        modifier = Modifier.padding(SafeMeshSpacing.Md),
                    )
                }
                OutlinedButton(
                    onClick = onRetryRoute,
                    shape = SafeMeshShapes.ButtonShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Retry Walking Route", color = SafeMeshColors.PrimaryBlue)
                }
            } else if (activeRoute != null && activeRoute.destination.id == destination.id) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
                ) {
                    Surface(
                        shape = SafeMeshShapes.ButtonShape,
                        color = SafeMeshColors.PrimaryBlueSoft,
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(modifier = Modifier.padding(SafeMeshSpacing.Md)) {
                            Text(
                                text = "Walking Distance",
                                style = MaterialTheme.typography.labelSmall,
                                color = SafeMeshColors.TextSecondary,
                            )
                            Text(
                                text = SafeRouteRepository.formatDistance(activeRoute.distanceMeters),
                                style = MaterialTheme.typography.titleMedium,
                                color = SafeMeshColors.PrimaryBlue,
                            )
                        }
                    }

                    Surface(
                        shape = SafeMeshShapes.ButtonShape,
                        color = SafeMeshColors.SafeGreenSoft,
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(modifier = Modifier.padding(SafeMeshSpacing.Md)) {
                            Text(
                                text = "Est. Walking Time",
                                style = MaterialTheme.typography.labelSmall,
                                color = SafeMeshColors.TextSecondary,
                            )
                            Text(
                                text = SafeRouteRepository.formatDuration(activeRoute.durationSeconds),
                                style = MaterialTheme.typography.titleMedium,
                                color = SafeMeshColors.SafeGreen,
                            )
                        }
                    }
                }

                Text(
                    text = "Source: ${activeRoute.providerName}. Estimates only — does not evaluate lighting, crime, or personal safety along the path.",
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextSecondary,
                )

                if (activeRoute.steps.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Route Steps (${activeRoute.steps.size})",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        activeRoute.steps.take(6).forEachIndexed { idx, step ->
                            Text(
                                text = "${idx + 1}. ${step.instruction} (${SafeRouteRepository.formatDistance(step.distanceMeters)})",
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextPrimary,
                            )
                        }
                        if (activeRoute.steps.size > 6) {
                            Text(
                                text = "+ ${activeRoute.steps.size - 6} more step(s) in external navigation",
                                style = MaterialTheme.typography.labelSmall,
                                color = SafeMeshColors.TextSecondary,
                            )
                        }
                    }
                }
            } else if (origin == null) {
                Text(
                    text = "Waiting for starting GPS coordinates to calculate the walking route.",
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.WarningText,
                )
            }

            if (!navigationErrorMessage.isNullOrBlank()) {
                Text(
                    text = navigationErrorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.ErrorText,
                )
            }

            Button(
                onClick = onOpenNavigation,
                shape = SafeMeshShapes.ButtonShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SafeMeshColors.PrimaryBlue,
                    contentColor = SafeMeshColors.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text("Open Walking Navigation", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun NearbySafetyPlacesCard(
    uiState: SafeRouteUiState,
    onRefreshNearbyPlaces: () -> Unit,
    onSelectPlaceAsDestination: (SafeRoutePlace) -> Unit,
) {
    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
        border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Xl),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Nearby Police & Hospitals",
                    style = MaterialTheme.typography.titleMedium,
                )
                TextButton(
                    onClick = onRefreshNearbyPlaces,
                    enabled = !uiState.isLoadingNearbyPlaces && uiState.origin != null,
                ) {
                    Text(
                        text = if (uiState.isLoadingNearbyPlaces) "Loading..." else "Refresh",
                        color = SafeMeshColors.PrimaryBlue,
                    )
                }
            }

            Text(
                text = "Verified OpenStreetMap amenities within 3 km of your starting location. Select any place to calculate a walking route there.",
                style = MaterialTheme.typography.bodySmall,
                color = SafeMeshColors.TextSecondary,
            )

            when {
                uiState.origin == null -> {
                    Text(
                        text = "Nearby emergency places are unavailable until a starting location is captured.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }

                uiState.isLoadingNearbyPlaces && uiState.nearbyPlaces.isEmpty() -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            color = SafeMeshColors.PrimaryBlue,
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = "Querying OpenStreetMap for nearby police stations and hospitals...",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                !uiState.nearbyPlacesErrorMessage.isNullOrBlank() -> {
                    Surface(
                        shape = SafeMeshShapes.ButtonShape,
                        color = SafeMeshColors.ErrorSurface,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = uiState.nearbyPlacesErrorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.ErrorText,
                            modifier = Modifier.padding(SafeMeshSpacing.Md),
                        )
                    }
                }

                uiState.nearbyPlaces.isEmpty() -> {
                    Text(
                        text = uiState.nearbyPlacesStatusMessage
                            ?: "No police stations or hospitals found in OpenStreetMap within 3 km.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }

                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm)) {
                        uiState.nearbyPlaces.forEach { place ->
                            NearbyPlaceRow(
                                place = place,
                                isSelected = uiState.selectedDestination?.id == place.id,
                                onRouteHere = { onSelectPlaceAsDestination(place) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NearbyPlaceRow(
    place: SafeRoutePlace,
    isSelected: Boolean,
    onRouteHere: () -> Unit,
) {
    val isPolice = place.category == SafeRoutePlaceCategory.POLICE_STATION
    val badgeBg = if (isPolice) SafeMeshColors.PrimaryBlueSoft else SafeMeshColors.ErrorSurface
    val badgeText = if (isPolice) SafeMeshColors.PrimaryBlue else SafeMeshColors.EmergencyRed
    val badgeLabel = if (isPolice) "Police" else "Hospital"

    Surface(
        shape = SafeMeshShapes.ButtonShape,
        color = if (isSelected) SafeMeshColors.PrimaryBlueSoft else SafeMeshColors.MainBackground,
        border = BorderStroke(1.dp, if (isSelected) SafeMeshColors.PrimaryBlue else SafeMeshColors.CardBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(SafeMeshSpacing.Md),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = SafeMeshSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Surface(
                    shape = SafeMeshShapes.PillShape,
                    color = badgeBg,
                ) {
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeText,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                Text(
                    text = place.name,
                    style = MaterialTheme.typography.titleSmall,
                )
                if (!place.subtitle.isNullOrBlank()) {
                    Text(
                        text = place.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }
                if (place.straightLineDistanceMeters != null) {
                    Text(
                        text = "${SafeRouteRepository.formatDistance(place.straightLineDistanceMeters)} straight-line (OSM)",
                        style = MaterialTheme.typography.labelSmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }
            }

            OutlinedButton(
                onClick = onRouteHere,
                shape = SafeMeshShapes.ButtonShape,
            ) {
                Text(
                    text = if (isSelected) "Selected" else "Walk Here",
                    color = SafeMeshColors.PrimaryBlue,
                )
            }
        }
    }
}

@Composable
private fun SafeRouteOsmMapView(
    origin: SafeRouteCoordinate?,
    originLabel: String,
    destination: SafeRoutePlace?,
    route: WalkingRoutePlan?,
    nearbyPlaces: List<SafeRoutePlace>,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val mapView = remember(context) {
        val appCtx = context.applicationContext
        Configuration.getInstance().apply {
            userAgentValue = HttpSafeRouteTransport.USER_AGENT
            osmdroidBasePath = File(appCtx.cacheDir, "osmdroid")
            osmdroidTileCache = File(appCtx.cacheDir, "osmdroid/tiles")
        }
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT)
            setOnTouchListener { view, _ ->
                view.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
        }
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onDetach()
        }
    }

    AndroidView(
        factory = { mapView },
        update = { view ->
            view.overlays.clear()
            val allPoints = mutableListOf<GeoPoint>()

            if (route != null && route.geometryPoints.size >= 2) {
                val routePoints = route.geometryPoints.map { GeoPoint(it.latitude, it.longitude) }
                allPoints.addAll(routePoints)
                val line = Polyline(view).apply {
                    setPoints(routePoints)
                    outlinePaint.color = android.graphics.Color.parseColor("#2584E8")
                    outlinePaint.strokeWidth = 10f
                }
                view.overlays.add(line)
            }

            nearbyPlaces.forEach { place ->
                val gp = GeoPoint(place.coordinate.latitude, place.coordinate.longitude)
                allPoints.add(gp)
                val prefix = if (place.category == SafeRoutePlaceCategory.POLICE_STATION) {
                    "[Police]"
                } else {
                    "[Hospital]"
                }
                val marker = Marker(view).apply {
                    position = gp
                    title = "$prefix ${place.name}"
                    snippet = place.subtitle
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                }
                view.overlays.add(marker)
            }

            if (origin != null) {
                val gp = GeoPoint(origin.latitude, origin.longitude)
                allPoints.add(gp)
                val marker = Marker(view).apply {
                    position = gp
                    title = originLabel
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                }
                view.overlays.add(marker)
            }

            if (destination != null) {
                val gp = GeoPoint(destination.coordinate.latitude, destination.coordinate.longitude)
                allPoints.add(gp)
                val marker = Marker(view).apply {
                    position = gp
                    title = "Destination: ${destination.name}"
                    snippet = destination.subtitle
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                }
                view.overlays.add(marker)
            }

            val cameraKey = listOf(
                origin?.latitude?.toString().orEmpty(),
                origin?.longitude?.toString().orEmpty(),
                destination?.id.orEmpty(),
                route?.geometryPoints?.size?.toString().orEmpty(),
                nearbyPlaces.size.toString(),
            ).joinToString("|")

            if (view.tag != cameraKey && allPoints.isNotEmpty()) {
                view.tag = cameraKey
                view.post {
                    if (allPoints.size == 1) {
                        view.controller.setZoom(15.5)
                        view.controller.setCenter(allPoints.first())
                    } else {
                        val bbox = BoundingBox.fromGeoPointsSafe(allPoints)
                        if (view.width > 0 && view.height > 0 &&
                            bbox.latNorth > bbox.latSouth &&
                            bbox.lonEast > bbox.lonWest
                        ) {
                            view.zoomToBoundingBox(bbox, true, 72)
                        } else {
                            view.controller.setZoom(14.5)
                            view.controller.setCenter(allPoints.first())
                        }
                    }
                }
            }

            view.invalidate()
        },
        modifier = Modifier.fillMaxSize(),
    )
}

private fun launchExternalWalkingNavigation(
    context: Context,
    origin: SafeRouteCoordinate?,
    destination: SafeRoutePlace,
    onError: (String) -> Unit,
) {
    val destLat = destination.coordinate.latitude
    val destLon = destination.coordinate.longitude
    val encodedName = Uri.encode(destination.name)
    val candidates = buildList {
        add(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse(String.format(Locale.US, "google.navigation:q=%.6f,%.6f&mode=w", destLat, destLon)),
            ),
        )
        add(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse(
                    String.format(Locale.US, "geo:%.6f,%.6f?q=%.6f,%.6f(%s)", destLat, destLon, destLat, destLon, encodedName),
                ),
            ),
        )
        if (origin != null) {
            add(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse(
                        String.format(
                            Locale.US,
                            "https://www.openstreetmap.org/directions?engine=fossgis_osrm_foot&route=%.6f%%2C%.6f%%3B%.6f%%2C%.6f",
                            origin.latitude,
                            origin.longitude,
                            destLat,
                            destLon,
                        ),
                    ),
                ),
            )
        }
    }

    for (intent in candidates) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
            return
        } catch (_: ActivityNotFoundException) {
            // Try next fallback intent
        }
    }
    onError("No maps or browser application is available on this device to open walking navigation.")
}
