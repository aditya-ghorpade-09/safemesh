package com.safemesh.app.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.safemesh.app.data.AuthSession
import com.safemesh.app.data.CitizenProfile
import com.safemesh.app.data.DeviceSyncStatus
import com.safemesh.app.data.ProfileContactsRepository
import com.safemesh.app.data.SafetyPinStatus
import com.safemesh.app.guardian.GuardianModeUiState
import com.safemesh.app.settings.SettingsPermissionAction
import com.safemesh.app.settings.SettingsPermissionItem
import com.safemesh.app.settings.SettingsPermissionKind
import com.safemesh.app.settings.SettingsPermissionStatus
import com.safemesh.app.ui.components.SafeMeshTopBar
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing

@Composable
fun SettingsScreen(
    session: AuthSession,
    citizenProfile: CitizenProfile?,
    emergencyContactsCount: Int?,
    safetyPinStatus: SafetyPinStatus?,
    guardianModeUiState: GuardianModeUiState,
    permissionItems: List<SettingsPermissionItem>,
    isMotionDetectionEnabled: Boolean,
    isMotionMonitoringActive: Boolean,
    motionStatusMessage: String?,
    isAutoCallEnabled: Boolean,
    hasCallPhonePermission: Boolean,
    autoCallStatusNote: String?,
    deviceSyncStatus: DeviceSyncStatus?,
    hasFcmToken: Boolean,
    appVersionName: String,
    appVersionCode: Int,
    isBusy: Boolean,
    onBack: () -> Unit,
    onOpenPersonalInformation: () -> Unit,
    onOpenEmergencyContacts: () -> Unit,
    onRequestPermission: (SettingsPermissionKind) -> Unit,
    onRetryDeviceSync: () -> Unit,
    onOpenSafetyPin: () -> Unit,
    onOpenGuardianMode: () -> Unit,
    onToggleMotionDetection: (Boolean) -> Unit,
    onToggleAutoCall: (Boolean) -> Unit,
    onOpenSafetyHelp: () -> Unit,
    onSignOutConfirmed: () -> Unit,
) {
    val context = LocalContext.current
    var showSignOutConfirm by remember { mutableStateOf(false) }

    if (showSignOutConfirm) {
        AlertDialog(
            onDismissRequest = { showSignOutConfirm = false },
            title = { Text("Sign Out of SafeMesh?") },
            text = {
                Text(
                    "Signing out clears your session on this device and stops any active Guardian location sharing.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSignOutConfirm = false
                        onSignOutConfirmed()
                    },
                ) {
                    Text("Sign Out", color = SafeMeshColors.EmergencyRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSignOutConfirm = false }) {
                    Text("Cancel", color = SafeMeshColors.TextPrimary)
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
                title = "Settings",
                subtitle = "Account, permissions & safety preferences",
                onBack = onBack,
            )

            // 1. Account
            SettingsSectionCard(title = "Account") {
                val accountSummary = listOfNotNull(
                    citizenProfile?.fullName?.trim()?.takeIf { it.isNotEmpty() },
                    citizenProfile?.phoneNumber?.trim()?.takeIf { it.isNotEmpty() },
                    session.email.trim().takeIf { it.isNotEmpty() },
                ).joinToString(" · ").ifEmpty { session.userId }

                SettingsNavigationRow(
                    title = "Personal Information",
                    subtitle = accountSummary,
                    badgeText = "Edit",
                    onClick = onOpenPersonalInformation,
                )
                HorizontalDivider(color = SafeMeshColors.CardBorder)
                SettingsNavigationRow(
                    title = "Emergency Contacts",
                    subtitle = "Up to ${ProfileContactsRepository.MAX_CONTACTS} trusted contacts in priority order",
                    badgeText = emergencyContactsCount?.let {
                        "$it / ${ProfileContactsRepository.MAX_CONTACTS}"
                    } ?: "Manage",
                    onClick = onOpenEmergencyContacts,
                )
            }

            // 2. Permissions
            SettingsSectionCard(title = "Permissions") {
                Text(
                    text = "Live Android permission status. Tap an action below only when you want to grant or adjust access.",
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextSecondary,
                )

                permissionItems.forEachIndexed { idx, item ->
                    if (idx > 0) {
                        HorizontalDivider(color = SafeMeshColors.CardBorder)
                    }
                    PermissionStatusBlock(
                        item = item,
                        onAction = {
                            when (item.action) {
                                SettingsPermissionAction.REQUEST_PERMISSION ->
                                    onRequestPermission(item.kind)
                                SettingsPermissionAction.OPEN_APP_SETTINGS ->
                                    openAndroidAppSettings(context)
                                SettingsPermissionAction.NONE -> Unit
                            }
                        },
                    )
                }

                HorizontalDivider(color = SafeMeshColors.CardBorder)
                val syncLabel = when (deviceSyncStatus) {
                    is DeviceSyncStatus.Synced ->
                        if (deviceSyncStatus.rotatedToken) "Registered (rotated token)" else "Registered"
                    DeviceSyncStatus.TokenPending -> "Waiting for FCM token"
                    is DeviceSyncStatus.RetryNeeded -> deviceSyncStatus.message
                    null -> if (hasFcmToken) "Available locally" else "Checking..."
                }
                Text(
                    text = "Push Registration: $syncLabel",
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextSecondary,
                )
                if (deviceSyncStatus is DeviceSyncStatus.RetryNeeded) {
                    OutlinedButton(
                        onClick = onRetryDeviceSync,
                        enabled = !isBusy,
                        shape = SafeMeshShapes.ButtonShape,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Retry Device Token Registration", color = SafeMeshColors.PrimaryBlue)
                    }
                }
            }

            // 3. Safety & Privacy
            SettingsSectionCard(title = "Safety & Privacy") {
                val pinLabel = when (safetyPinStatus) {
                    null -> "Unknown"
                    else -> if (safetyPinStatus.hasSafetyPin) "Configured" else "Not configured"
                }
                SettingsNavigationRow(
                    title = "Safety PIN",
                    subtitle = "Server-verified PIN required to cancel SOS or Safe Timer alerts",
                    badgeText = pinLabel,
                    badgePositive = safetyPinStatus?.hasSafetyPin == true,
                    onClick = onOpenSafetyPin,
                )
                HorizontalDivider(color = SafeMeshColors.CardBorder)
                val guardianLabel = when {
                    guardianModeUiState.isSharingActive -> "Sharing Active"
                    guardianModeUiState.isGuardianModeEnabled -> "Enabled (Paused)"
                    else -> "Off"
                }
                SettingsNavigationRow(
                    title = "Guardian Mode",
                    subtitle = "Respond to SOS alerts within 100m",
                    badgeText = guardianLabel,
                    badgePositive = guardianModeUiState.isSharingActive,
                    onClick = onOpenGuardianMode,
                )
                HorizontalDivider(color = SafeMeshColors.CardBorder)
                Row(
                    modifier = Modifier.fillMaxWidth(),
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
                            text = "Motion Detection (Phone Snatch SOS)",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = "OFF by default. Monitors accelerometer motion (28.0 m/s² threshold, 10s cooldown) including while locked, with a 5-second PIN-free cancelable countdown.",
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.TextSecondary,
                        )
                        Text(
                            text = when {
                                !motionStatusMessage.isNullOrBlank() -> motionStatusMessage
                                isMotionMonitoringActive -> "Status: Active foreground motion monitoring"
                                isMotionDetectionEnabled -> "Status: Starting monitoring..."
                                else -> "Status: Off"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = when {
                                !motionStatusMessage.isNullOrBlank() -> SafeMeshColors.ErrorText
                                isMotionMonitoringActive -> SafeMeshColors.SafeGreen
                                else -> SafeMeshColors.TextSecondary
                            },
                        )
                    }
                    Switch(
                        checked = isMotionDetectionEnabled,
                        onCheckedChange = onToggleMotionDetection,
                        enabled = !isBusy,
                    )
                }
                HorizontalDivider(color = SafeMeshColors.CardBorder)
                Row(
                    modifier = Modifier.fillMaxWidth(),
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
                            text = "Auto-Call First Emergency Contact",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = "OFF by default. Places an outgoing call automatically to your #1 emergency contact when a new SOS activates. Standard carrier charges may apply.",
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.TextSecondary,
                        )
                        if (!autoCallStatusNote.isNullOrBlank()) {
                            Text(
                                text = autoCallStatusNote,
                                style = MaterialTheme.typography.labelSmall,
                                color = SafeMeshColors.WarningText,
                            )
                        } else if (isAutoCallEnabled && !hasCallPhonePermission) {
                            Text(
                                text = "Phone Call permission needed for automatic calling.",
                                style = MaterialTheme.typography.labelSmall,
                                color = SafeMeshColors.WarningText,
                            )
                        }
                    }
                    Switch(
                        checked = isAutoCallEnabled,
                        onCheckedChange = onToggleAutoCall,
                        enabled = !isBusy,
                    )
                }
                HorizontalDivider(color = SafeMeshColors.CardBorder)
                Text(
                    text = "Location Sharing & Privacy: Location sharing operates only while you actively start Guardian location sharing or during an active SOS. Your Guardian discovery coordinates are removed when you stop sharing or sign out and are never exposed to citizens, other guardians, or admins.",
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextSecondary,
                )
            }

            // 4. Other
            SettingsSectionCard(title = "Other") {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "About SafeMesh",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = "SafeMesh Android · Version $appVersionName (Build $appVersionCode)",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }
                HorizontalDivider(color = SafeMeshColors.CardBorder)
                SettingsNavigationRow(
                    title = "Help & Safety Information",
                    subtitle = "Emergency 112 dialer, location sharing, checklist, and safety tips",
                    badgeText = "Toolkit",
                    onClick = onOpenSafetyHelp,
                )
                HorizontalDivider(color = SafeMeshColors.CardBorder)
                Spacer(modifier = Modifier.height(SafeMeshSpacing.Xs))
                Button(
                    onClick = { showSignOutConfirm = true },
                    enabled = !isBusy,
                    shape = SafeMeshShapes.ButtonShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SafeMeshColors.EmergencyRed,
                        contentColor = SafeMeshColors.White,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            color = SafeMeshColors.White,
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Text("Sign Out", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Lg))
        }
    }
}

@Composable
fun PersonalInformationScreen(
    session: AuthSession,
    citizenProfile: CitizenProfile?,
    isLoadingProfile: Boolean,
    isSavingProfile: Boolean,
    profileErrorMessage: String?,
    profileSuccessMessage: String?,
    onBack: () -> Unit,
    onRefreshProfile: () -> Unit,
    onSaveProfile: (fullName: String, phoneNumber: String, emergencyNotes: String) -> Unit,
) {
    var fullNameInput by remember(citizenProfile?.id) {
        mutableStateOf(citizenProfile?.fullName.orEmpty())
    }
    var phoneInput by remember(citizenProfile?.id) {
        mutableStateOf(citizenProfile?.phoneNumber.orEmpty())
    }
    var emergencyNotesInput by remember(citizenProfile?.id) {
        mutableStateOf(citizenProfile?.emergencyNotes.orEmpty())
    }

    LaunchedEffect(citizenProfile?.fullName, citizenProfile?.phoneNumber, citizenProfile?.emergencyNotes) {
        if (citizenProfile != null && !isSavingProfile) {
            fullNameInput = citizenProfile.fullName
            phoneInput = citizenProfile.phoneNumber.orEmpty()
            emergencyNotesInput = citizenProfile.emergencyNotes.orEmpty()
        }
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
                title = "Personal Information",
                subtitle = "Profile details shared during emergencies",
                onBack = onBack,
            )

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
                        text = "Account Email: ${session.email.ifBlank { session.userId }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )

                    if (isLoadingProfile && citizenProfile == null) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                color = SafeMeshColors.PrimaryBlue,
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Text("Loading profile...", style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    if (!profileErrorMessage.isNullOrBlank()) {
                        Surface(
                            shape = SafeMeshShapes.ButtonShape,
                            color = SafeMeshColors.ErrorSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(SafeMeshSpacing.Md),
                                verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Xs),
                            ) {
                                Text(
                                    text = profileErrorMessage,
                                    color = SafeMeshColors.ErrorText,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                TextButton(onClick = onRefreshProfile, enabled = !isLoadingProfile) {
                                    Text("Retry", color = SafeMeshColors.PrimaryBlue)
                                }
                            }
                        }
                    }

                    if (!profileSuccessMessage.isNullOrBlank()) {
                        Surface(
                            shape = SafeMeshShapes.ButtonShape,
                            color = SafeMeshColors.SafeGreenSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = profileSuccessMessage,
                                color = SafeMeshColors.SafeGreen,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(SafeMeshSpacing.Md),
                            )
                        }
                    }

                    OutlinedTextField(
                        value = fullNameInput,
                        onValueChange = { fullNameInput = it },
                        label = { Text("Full Name") },
                        singleLine = true,
                        enabled = !isSavingProfile,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = phoneInput,
                        onValueChange = { phoneInput = it },
                        label = { Text("Phone Number") },
                        placeholder = { Text("+919876543210") },
                        singleLine = true,
                        enabled = !isSavingProfile,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = emergencyNotesInput,
                        onValueChange = { emergencyNotesInput = it },
                        label = { Text("Emergency Notes (optional)") },
                        placeholder = { Text("Allergies, blood type, medical context") },
                        minLines = 2,
                        maxLines = 4,
                        enabled = !isSavingProfile,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Button(
                        onClick = { onSaveProfile(fullNameInput, phoneInput, emergencyNotesInput) },
                        enabled = !isSavingProfile && fullNameInput.trim().isNotEmpty(),
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.PrimaryBlue,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        if (isSavingProfile) {
                            CircularProgressIndicator(
                                color = SafeMeshColors.White,
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Text("Save Profile", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit,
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
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
            )
            content()
        }
    }
}

@Composable
private fun SettingsNavigationRow(
    title: String,
    subtitle: String,
    badgeText: String,
    badgePositive: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = SafeMeshSpacing.Xs),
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
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = SafeMeshColors.TextPrimary,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = SafeMeshColors.TextSecondary,
            )
        }
        Surface(
            shape = SafeMeshShapes.PillShape,
            color = if (badgePositive) SafeMeshColors.SafeGreenSoft else SafeMeshColors.PrimaryBlueSoft,
        ) {
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelMedium,
                color = if (badgePositive) SafeMeshColors.SafeGreen else SafeMeshColors.PrimaryBlue,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun PermissionStatusBlock(
    item: SettingsPermissionItem,
    onAction: () -> Unit,
) {
    val (pillBg, pillText) = when (item.status) {
        SettingsPermissionStatus.GRANTED ->
            SafeMeshColors.SafeGreenSoft to SafeMeshColors.SafeGreen
        SettingsPermissionStatus.NOT_GRANTED ->
            SafeMeshColors.WarningSurface to SafeMeshColors.WarningText
        SettingsPermissionStatus.NOT_REQUIRED ->
            SafeMeshColors.MainBackground to SafeMeshColors.TextSecondary
    }

    Column(verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Xs)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleSmall,
                color = SafeMeshColors.TextPrimary,
            )
            Surface(
                shape = SafeMeshShapes.PillShape,
                color = pillBg,
            ) {
                Text(
                    text = item.status.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = pillText,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
        Text(
            text = item.explanation,
            style = MaterialTheme.typography.bodySmall,
            color = SafeMeshColors.TextSecondary,
        )
        val label = item.action.buttonLabel
        if (label != null) {
            OutlinedButton(
                onClick = onAction,
                shape = SafeMeshShapes.ButtonShape,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(label, color = SafeMeshColors.PrimaryBlue)
            }
        }
    }
}

private fun openAndroidAppSettings(context: Context) {
    val appSettings = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(appSettings) }
        .onFailure {
            val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
}
