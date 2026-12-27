package com.safemesh.app.ui.screens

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.safemesh.app.R
import com.safemesh.app.guardian.AcceptedIncidentLocation
import com.safemesh.app.guardian.GuardianAssignmentItem
import com.safemesh.app.guardian.GuardianAssignmentStatus
import com.safemesh.app.guardian.GuardianModeUiState
import com.safemesh.app.ui.components.SafeMeshCard
import com.safemesh.app.ui.components.SafeMeshDisplayFormatters
import com.safemesh.app.ui.components.SafeMeshFeedbackBanner
import com.safemesh.app.ui.components.SafeMeshSkeletonCard
import com.safemesh.app.ui.components.SafeMeshStaggeredSection
import com.safemesh.app.ui.components.SafeMeshStatusPill
import com.safemesh.app.ui.components.SafeMeshStatusTone
import com.safemesh.app.ui.components.SafeMeshTopBar
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun GuardianModeScreen(
    uiState: GuardianModeUiState,
    onBack: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onToggleGuardianMode: (Boolean) -> Unit,
    onStartLocationSharing: () -> Unit,
    onStopLocationSharing: () -> Unit,
    onSendImmediateUpdate: () -> Unit,
    onRefreshAssignments: () -> Unit = {},
    onAcceptAssignment: (incidentId: String) -> Unit = {},
    onConfirmConcurrentAccept: () -> Unit = {},
    onDismissConcurrentWarning: () -> Unit = {},
    onRejectAssignment: (incidentId: String, reason: String?) -> Unit = { _, _ -> },
    onWithdrawAssignment: (incidentId: String, reason: String?) -> Unit = { _, _ -> },
    onRefreshAcceptedLocation: (incidentId: String) -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current
    var rejectDialogIncidentId by remember { mutableStateOf<String?>(null) }
    var rejectReasonInput by remember { mutableStateOf("") }
    var withdrawDialogIncidentId by remember { mutableStateOf<String?>(null) }
    var withdrawReasonInput by remember { mutableStateOf("") }

    if (uiState.pendingConcurrentAcceptIncidentId != null) {
        AlertDialog(
            onDismissRequest = onDismissConcurrentWarning,
            title = { Text("Concurrent Active SOS Alert") },
            text = {
                Text(
                    "You have already accepted ${uiState.pendingConcurrentCount} other active SOS alert(s). Do you want to accept this incident as well?",
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmConcurrentAccept) {
                    Text("Accept Both", color = SafeMeshColors.SafeGreen)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissConcurrentWarning) {
                    Text("Cancel", color = SafeMeshColors.TextPrimary)
                }
            },
        )
    }

    if (rejectDialogIncidentId != null) {
        val targetId = rejectDialogIncidentId!!
        AlertDialog(
            onDismissRequest = { rejectDialogIncidentId = null },
            title = { Text("Decline SOS Assignment") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm)) {
                    Text("Are you sure you want to decline this nearby SOS request? You can add an optional reason.")
                    OutlinedTextField(
                        value = rejectReasonInput,
                        onValueChange = { rejectReasonInput = it },
                        label = { Text("Reason (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val reason = rejectReasonInput.trim().takeIf { it.isNotEmpty() }
                        rejectDialogIncidentId = null
                        rejectReasonInput = ""
                        onRejectAssignment(targetId, reason)
                    },
                ) {
                    Text("Decline", color = SafeMeshColors.EmergencyRed)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        rejectDialogIncidentId = null
                        rejectReasonInput = ""
                    },
                ) {
                    Text("Cancel", color = SafeMeshColors.TextPrimary)
                }
            },
        )
    }

    if (withdrawDialogIncidentId != null) {
        val targetId = withdrawDialogIncidentId!!
        AlertDialog(
            onDismissRequest = { withdrawDialogIncidentId = null },
            title = { Text("Withdraw From Assignment") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm)) {
                    Text("Withdraw from this SOS assignment? Please share an optional note for dispatch records.")
                    OutlinedTextField(
                        value = withdrawReasonInput,
                        onValueChange = { withdrawReasonInput = it },
                        label = { Text("Withdrawal note (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val reason = withdrawReasonInput.trim().takeIf { it.isNotEmpty() }
                        withdrawDialogIncidentId = null
                        withdrawReasonInput = ""
                        onWithdrawAssignment(targetId, reason)
                    },
                ) {
                    Text("Withdraw", color = SafeMeshColors.EmergencyRed)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        withdrawDialogIncidentId = null
                        withdrawReasonInput = ""
                    },
                ) {
                    Text("Keep Assignment", color = SafeMeshColors.TextPrimary)
                }
            },
        )
    }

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
                title = "Guardian Mode",
                subtitle = "100m community emergency response",
                onBack = onBack,
            )

            // 1. Guardian Mode Toggle Card
            SafeMeshStaggeredSection(index = 0) {
                SafeMeshCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(SafeMeshShapes.IconBadgeShape)
                                .background(
                                    if (uiState.isSharingActive) SafeMeshColors.SafeGreenSoft else SafeMeshColors.PrimaryBlueSoft,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_nearby_guardian),
                                contentDescription = "Guardian Mode",
                                tint = if (uiState.isSharingActive) SafeMeshColors.SafeGreen else SafeMeshColors.PrimaryBlue,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Community Guardian",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Receive nearby SOS alerts within 100 meters.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                            )
                        }
                        Switch(
                            checked = uiState.isGuardianModeEnabled,
                            onCheckedChange = onToggleGuardianMode,
                            enabled = !uiState.isUpdatingProfile,
                        )
                    }

                    Text(
                        text = "Your discovery coordinates are used strictly server-side for 100m matching and are never shown to citizens, other guardians, or admins. They clear automatically when sharing stops or you sign out.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }
            }

            // 2. Location Permission Warning (only when needed)
            if (!uiState.hasLocationPermission) {
                SafeMeshFeedbackBanner(
                    message = if (uiState.locationPermissionDenied) {
                        "Location permission denied. SafeMesh needs location access to verify you are within 100m while Guardian sharing is active."
                    } else {
                        "Location permission required to start Guardian sharing."
                    },
                    tone = if (uiState.locationPermissionDenied) SafeMeshStatusTone.DANGER else SafeMeshStatusTone.WARNING,
                    actionLabel = "Grant",
                    onAction = onRequestLocationPermission,
                )
            }

            // 3. Location Sharing Status Card
            SafeMeshStaggeredSection(index = 1) {
                SafeMeshCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Location Sharing Status",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        SafeMeshStatusPill(
                            label = if (uiState.isSharingActive) "Sharing Live" else "Paused",
                            tone = if (uiState.isSharingActive) SafeMeshStatusTone.SUCCESS else SafeMeshStatusTone.NEUTRAL,
                            livePulse = uiState.isSharingActive,
                        )
                    }

                    GuardianStatusRow(
                        label = "Guardian Mode",
                        value = if (uiState.isGuardianModeEnabled) "Enabled" else "Off",
                        tone = if (uiState.isGuardianModeEnabled) SafeMeshStatusTone.SUCCESS else SafeMeshStatusTone.NEUTRAL,
                    )

                    GuardianStatusRow(
                        label = "Availability",
                        value = if (uiState.isAvailable) "Available" else "Unavailable",
                        tone = if (uiState.isAvailable) SafeMeshStatusTone.SUCCESS else SafeMeshStatusTone.WARNING,
                    )

                    GuardianStatusRow(
                        label = "Device GPS",
                        value = if (uiState.isGpsEnabled) "Ready" else "Disabled",
                        tone = if (uiState.isGpsEnabled) SafeMeshStatusTone.SUCCESS else SafeMeshStatusTone.DANGER,
                    )

                    HorizontalDivider(color = SafeMeshColors.CardBorder)

                    GuardianMetricRow(
                        label = "Last Location Update",
                        value = SafeMeshDisplayFormatters.formatRelativeTime(uiState.lastUploadedAtIso),
                    )

                    GuardianMetricRow(
                        label = "Location Accuracy",
                        value = uiState.lastAccuracyMeters?.let { "~${it.roundToInt()} m" }
                            ?: "Waiting for GPS fix",
                    )

                    // Primary Start / Stop Sharing Controls inside cohesive section
                    Spacer(modifier = Modifier.height(SafeMeshSpacing.Xs))
                    if (!uiState.isSharingActive) {
                        Button(
                            onClick = onStartLocationSharing,
                            enabled = !uiState.isUpdatingProfile && uiState.hasLocationPermission,
                            shape = SafeMeshShapes.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SafeMeshColors.SafeGreen,
                                contentColor = SafeMeshColors.White,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                        ) {
                            if (uiState.isUpdatingProfile) {
                                CircularProgressIndicator(
                                    color = SafeMeshColors.White,
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text("Start Location Sharing", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    } else {
                        Button(
                            onClick = onStopLocationSharing,
                            enabled = !uiState.isUpdatingProfile,
                            shape = SafeMeshShapes.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SafeMeshColors.EmergencyRed,
                                contentColor = SafeMeshColors.White,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                        ) {
                            if (uiState.isUpdatingProfile) {
                                CircularProgressIndicator(
                                    color = SafeMeshColors.White,
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text("Stop Location Sharing", style = MaterialTheme.typography.labelLarge)
                            }
                        }

                        OutlinedButton(
                            onClick = onSendImmediateUpdate,
                            enabled = !uiState.isUpdatingProfile && !uiState.isUploadingLocation && uiState.hasLocationPermission,
                            shape = SafeMeshShapes.ButtonShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                        ) {
                            if (uiState.isUploadingLocation) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircularProgressIndicator(
                                        color = SafeMeshColors.PrimaryBlue,
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                    Text("Updating Location...", color = SafeMeshColors.PrimaryBlue)
                                }
                            } else {
                                Text("Refresh Location Now", color = SafeMeshColors.PrimaryBlue)
                            }
                        }
                    }
                }
            }

            // Compact Status / Error Feedback Indicators (separate from status rows)
            SafeMeshFeedbackBanner(
                message = uiState.errorMessage,
                tone = SafeMeshStatusTone.DANGER,
            )
            SafeMeshFeedbackBanner(
                message = if (uiState.errorMessage.isNullOrBlank()) uiState.statusMessage else null,
                tone = SafeMeshStatusTone.SUCCESS,
            )

            // 4. Assigned SOS Alerts Card
            SafeMeshStaggeredSection(index = 2) {
                SafeMeshCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Assigned SOS Alerts",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Coordinates unlock only while you accept an active SOS.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                            )
                        }
                        TextButton(
                            onClick = onRefreshAssignments,
                            enabled = !uiState.isLoadingAssignments && uiState.respondingIncidentId == null,
                        ) {
                            Text(
                                text = if (uiState.isLoadingAssignments) "Refreshing..." else "Refresh",
                                color = SafeMeshColors.PrimaryBlue,
                            )
                        }
                    }

                    SafeMeshFeedbackBanner(
                        message = uiState.assignmentStatusMessage,
                        tone = SafeMeshStatusTone.SUCCESS,
                    )
                    SafeMeshFeedbackBanner(
                        message = uiState.assignmentErrorMessage,
                        tone = SafeMeshStatusTone.DANGER,
                    )

                    if (uiState.isLoadingAssignments && uiState.assignments.isEmpty()) {
                        SafeMeshSkeletonCard(lines = 3)
                    } else if (uiState.assignments.isEmpty()) {
                        Surface(
                            shape = SafeMeshShapes.SubCardShape,
                            color = SafeMeshColors.SubtleSurface,
                            border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "No nearby SOS alerts have been assigned to you yet.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                                modifier = Modifier.padding(SafeMeshSpacing.Lg),
                            )
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md)) {
                            uiState.assignments.forEach { assignment ->
                                GuardianAssignmentCard(
                                    assignment = assignment,
                                    acceptedLocation = uiState.acceptedIncidentLocations[assignment.incidentId],
                                    isLoadingLocation = uiState.isLoadingAssignments,
                                    isAvailable = uiState.isAvailable,
                                    isBusy = uiState.respondingIncidentId == assignment.incidentId,
                                    isFocusedFromAlert = uiState.focusedIncidentId == assignment.incidentId,
                                    onAccept = { onAcceptAssignment(assignment.incidentId) },
                                    onReject = {
                                        rejectReasonInput = ""
                                        rejectDialogIncidentId = assignment.incidentId
                                    },
                                    onWithdraw = {
                                        withdrawReasonInput = ""
                                        withdrawDialogIncidentId = assignment.incidentId
                                    },
                                    onRefreshLocation = { onRefreshAcceptedLocation(assignment.incidentId) },
                                    onOpenMaps = { lat, lng ->
                                        val url = String.format(
                                            Locale.US,
                                            "https://maps.google.com/?q=%.6f,%.6f",
                                            lat,
                                            lng,
                                        )
                                        runCatching { uriHandler.openUri(url) }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Lg))
        }
    }
}

@Composable
private fun GuardianAssignmentCard(
    assignment: GuardianAssignmentItem,
    acceptedLocation: AcceptedIncidentLocation?,
    isLoadingLocation: Boolean,
    isAvailable: Boolean,
    isBusy: Boolean,
    isFocusedFromAlert: Boolean = false,
    onAccept: () -> Unit,
    onReject: () -> Unit,
    onWithdraw: () -> Unit,
    onRefreshLocation: () -> Unit,
    onOpenMaps: (Double, Double) -> Unit,
) {
    val status = assignment.status
    val isPending = status == GuardianAssignmentStatus.NOTIFIED
    val isAccepted = status == GuardianAssignmentStatus.ACCEPTED
    val isActiveIncident = isAccepted && acceptedLocation != null && acceptedLocation.status == "active"

    val (cardTitle, statusLabel, statusTone) = when (status) {
        GuardianAssignmentStatus.NOTIFIED ->
            Triple("Nearby SOS Request", "Pending Response", SafeMeshStatusTone.DANGER)
        GuardianAssignmentStatus.ACCEPTED -> when {
            isActiveIncident ->
                Triple("Active SOS Assignment", "Accepted · Active", SafeMeshStatusTone.SUCCESS)
            isLoadingLocation ->
                Triple("Accepted SOS Assignment", "Checking Status", SafeMeshStatusTone.INFO)
            else ->
                Triple("SOS Assignment Closed", "Unavailable / Closed", SafeMeshStatusTone.NEUTRAL)
        }
        GuardianAssignmentStatus.REJECTED ->
            Triple("SOS Request", "Declined", SafeMeshStatusTone.NEUTRAL)
        GuardianAssignmentStatus.WITHDRAWN ->
            Triple("SOS Assignment", "Withdrawn", SafeMeshStatusTone.NEUTRAL)
        GuardianAssignmentStatus.EXPIRED ->
            Triple("SOS Request", "Expired", SafeMeshStatusTone.WARNING)
    }

    val borderColor = when {
        isPending -> SafeMeshColors.EmergencyRed
        isFocusedFromAlert -> SafeMeshColors.PrimaryBlue
        isActiveIncident -> SafeMeshColors.SafeGreen
        else -> SafeMeshColors.CardBorder
    }

    Surface(
        shape = SafeMeshShapes.SubCardShape,
        color = SafeMeshColors.SubtleSurface,
        border = BorderStroke(if (isFocusedFromAlert) 2.dp else 1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
        ) {
            if (isFocusedFromAlert) {
                SafeMeshStatusPill(label = "Opened from Alert Notification", tone = SafeMeshStatusTone.INFO)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = cardTitle,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                SafeMeshStatusPill(
                    label = statusLabel,
                    tone = statusTone,
                    livePulse = isPending || isActiveIncident,
                )
            }

            if (assignment.distanceMeters != null) {
                Text(
                    text = "Distance when alerted: ~${assignment.distanceMeters.roundToInt()} m",
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextPrimary,
                )
            }

            val timelineLine = when (status) {
                GuardianAssignmentStatus.NOTIFIED ->
                    "Alerted ${SafeMeshDisplayFormatters.formatRelativeTime(assignment.notifiedAt)}"
                GuardianAssignmentStatus.ACCEPTED ->
                    "Accepted ${SafeMeshDisplayFormatters.formatRelativeTime(assignment.respondedAt ?: assignment.notifiedAt)}"
                GuardianAssignmentStatus.REJECTED ->
                    "Declined ${SafeMeshDisplayFormatters.formatRelativeTime(assignment.respondedAt ?: assignment.notifiedAt)}"
                GuardianAssignmentStatus.WITHDRAWN ->
                    "Withdrawn ${SafeMeshDisplayFormatters.formatRelativeTime(assignment.withdrawnAt ?: assignment.respondedAt)}"
                GuardianAssignmentStatus.EXPIRED ->
                    "Expired ${SafeMeshDisplayFormatters.formatRelativeTime(assignment.expiredAt ?: assignment.notifiedAt)}"
            }
            Text(
                text = timelineLine,
                style = MaterialTheme.typography.bodySmall,
                color = SafeMeshColors.TextSecondary,
            )

            when {
                isPending -> {
                    if (!isAvailable) {
                        Text(
                            text = "Start Location Sharing above before accepting this SOS request.",
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.WarningText,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                    ) {
                        OutlinedButton(
                            onClick = onReject,
                            enabled = !isBusy,
                            shape = SafeMeshShapes.ButtonShape,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text("Decline", color = SafeMeshColors.EmergencyRed)
                        }
                        Button(
                            onClick = onAccept,
                            enabled = !isBusy && isAvailable,
                            shape = SafeMeshShapes.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SafeMeshColors.SafeGreen,
                                contentColor = SafeMeshColors.White,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            if (isBusy) {
                                CircularProgressIndicator(
                                    color = SafeMeshColors.White,
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text("Accept SOS")
                            }
                        }
                    }
                }

                isActiveIncident -> {
                    if (acceptedLocation!!.latitude != null && acceptedLocation.longitude != null) {
                        Surface(
                            shape = SafeMeshShapes.SubCardShape,
                            color = SafeMeshColors.CardSurface,
                            border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(SafeMeshSpacing.Md),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "Citizen Coordinates: %.5f, %.5f",
                                        acceptedLocation.latitude,
                                        acceptedLocation.longitude,
                                    ),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = SafeMeshColors.TextPrimary,
                                )
                                Text(
                                    text = "${SafeMeshDisplayFormatters.formatSosLocationSummary(acceptedLocation.locationStatus)} · ${SafeMeshDisplayFormatters.formatRelativeTime(acceptedLocation.recordedAtIso ?: acceptedLocation.triggeredAtIso)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SafeMeshColors.TextSecondary,
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                        ) {
                            Button(
                                onClick = {
                                    onOpenMaps(acceptedLocation.latitude, acceptedLocation.longitude)
                                },
                                shape = SafeMeshShapes.ButtonShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SafeMeshColors.PrimaryBlue,
                                    contentColor = SafeMeshColors.White,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                            ) {
                                Text("Open Map")
                            }
                            OutlinedButton(
                                onClick = onRefreshLocation,
                                enabled = !isBusy,
                                shape = SafeMeshShapes.ButtonShape,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                            ) {
                                Text("Refresh Loc", color = SafeMeshColors.PrimaryBlue)
                            }
                        }
                    } else {
                        Text(
                            text = "The SOS alert is active, but the citizen's device could not share GPS coordinates yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.WarningText,
                        )
                        OutlinedButton(
                            onClick = onRefreshLocation,
                            enabled = !isBusy,
                            shape = SafeMeshShapes.ButtonShape,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Check for Coordinates", color = SafeMeshColors.PrimaryBlue)
                        }
                    }

                    OutlinedButton(
                        onClick = onWithdraw,
                        enabled = !isBusy,
                        shape = SafeMeshShapes.ButtonShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text("Withdraw From Assignment", color = SafeMeshColors.EmergencyRed)
                    }
                }

                isAccepted -> {
                    Text(
                        text = if (isLoadingLocation) {
                            "Checking whether this SOS incident is still active..."
                        } else {
                            "Incident coordinates are unavailable or this SOS incident has already closed."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }

                else -> {
                    val closedNote = when (status) {
                        GuardianAssignmentStatus.REJECTED -> "You declined this SOS request."
                        GuardianAssignmentStatus.WITHDRAWN -> "You withdrew from this SOS assignment."
                        GuardianAssignmentStatus.EXPIRED -> "This assignment expired and is no longer actionable."
                        else -> ""
                    }
                    if (closedNote.isNotEmpty()) {
                        Text(
                            text = closedNote,
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.TextSecondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GuardianStatusRow(
    label: String,
    value: String,
    tone: SafeMeshStatusTone,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        SafeMeshStatusPill(label = value, tone = tone)
    }
}

@Composable
private fun GuardianMetricRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = SafeMeshColors.TextSecondary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            color = SafeMeshColors.TextPrimary,
        )
    }
}
