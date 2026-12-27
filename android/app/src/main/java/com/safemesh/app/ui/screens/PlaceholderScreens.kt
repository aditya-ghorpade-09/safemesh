package com.safemesh.app.ui.screens

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import com.safemesh.app.ui.components.SafeMeshTopBar
import androidx.compose.ui.unit.dp
import com.safemesh.app.R
import com.safemesh.app.data.AuthSession
import com.safemesh.app.data.CitizenProfile
import com.safemesh.app.data.DeviceSyncStatus
import com.safemesh.app.data.ProfileContactsRepository
import com.safemesh.app.data.SafetyPinStatus
import com.safemesh.app.fcm.SafeMeshNotificationManager
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing

@Composable
fun FeaturePlaceholderScreen(
    feature: SafeMeshFeature,
    onBack: () -> Unit,
) {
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
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Xl),
        ) {
            SubScreenTopBar(
                title = feature.title,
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
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(SafeMeshShapes.IconBadgeShape)
                            .background(SafeMeshColors.PrimaryBlueSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(feature.iconRes),
                            contentDescription = feature.title,
                            tint = SafeMeshColors.PrimaryBlue,
                            modifier = Modifier.size(28.dp),
                        )
                    }

                    Text(
                        text = feature.title,
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        text = feature.subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = SafeMeshColors.TextSecondary,
                    )
                    Text(
                        text = "This screen is a placeholder for ${feature.title}. Backend integration and feature logic will be implemented in a dedicated upcoming SafeMesh phase.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }
            }
        }
    }
}

@Composable
fun ProfileSettingsScreen(
    session: AuthSession,
    citizenProfile: CitizenProfile?,
    isLoadingProfile: Boolean,
    isSavingProfile: Boolean,
    profileErrorMessage: String?,
    profileSuccessMessage: String?,
    emergencyContactsCount: Int?,
    deviceSyncStatus: DeviceSyncStatus?,
    safetyPinStatus: SafetyPinStatus?,
    hasNotificationPermission: Boolean,
    hasSmsPermission: Boolean = false,
    smsPermissionDenied: Boolean = false,
    hasFcmToken: Boolean,
    isBusy: Boolean,
    onBack: () -> Unit,
    onRefreshProfile: () -> Unit,
    onSaveProfile: (fullName: String, phoneNumber: String, emergencyNotes: String) -> Unit,
    onOpenEmergencyContacts: () -> Unit,
    onOpenSafetyPinSetup: () -> Unit,
    onRequestPermission: () -> Unit,
    onRequestSmsPermission: () -> Unit = {},
    onRetryDeviceSync: () -> Unit,
    onSignOut: () -> Unit,
) {
    var isEditingProfile by remember { mutableStateOf(false) }
    var fullNameInput by remember { mutableStateOf("") }
    var phoneInput by remember { mutableStateOf("") }
    var emergencyNotesInput by remember { mutableStateOf("") }

    LaunchedEffect(profileSuccessMessage) {
        if (!profileSuccessMessage.isNullOrBlank()) {
            isEditingProfile = false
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
            SubScreenTopBar(
                title = "Profile & Settings",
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
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Citizen Profile",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (!isEditingProfile && citizenProfile != null) {
                            TextButton(
                                onClick = {
                                    fullNameInput = citizenProfile.fullName
                                    phoneInput = citizenProfile.phoneNumber.orEmpty()
                                    emergencyNotesInput = citizenProfile.emergencyNotes.orEmpty()
                                    isEditingProfile = true
                                },
                                enabled = !isBusy && !isSavingProfile,
                            ) {
                                Text("Edit", color = SafeMeshColors.PrimaryBlue)
                            }
                        }
                    }

                    Text(
                        text = session.email.ifBlank { session.userId },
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
                        Card(
                            shape = SafeMeshShapes.ButtonShape,
                            colors = CardDefaults.cardColors(containerColor = SafeMeshColors.ErrorSurface),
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
                                if (citizenProfile == null) {
                                    TextButton(onClick = onRefreshProfile, enabled = !isLoadingProfile) {
                                        Text("Retry", color = SafeMeshColors.PrimaryBlue)
                                    }
                                }
                            }
                        }
                    }

                    if (!profileSuccessMessage.isNullOrBlank()) {
                        Card(
                            shape = SafeMeshShapes.ButtonShape,
                            colors = CardDefaults.cardColors(containerColor = SafeMeshColors.SafeGreenSoft),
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

                    if (isEditingProfile) {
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
                            label = { Text("Phone Number (optional)") },
                            placeholder = { Text("e.g. +919876543210") },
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                        ) {
                            OutlinedButton(
                                onClick = { isEditingProfile = false },
                                enabled = !isSavingProfile,
                                shape = SafeMeshShapes.ButtonShape,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Cancel", color = SafeMeshColors.TextPrimary)
                            }
                            Button(
                                onClick = {
                                    onSaveProfile(fullNameInput, phoneInput, emergencyNotesInput)
                                },
                                enabled = !isSavingProfile && fullNameInput.trim().isNotEmpty(),
                                shape = SafeMeshShapes.ButtonShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SafeMeshColors.PrimaryBlue,
                                    contentColor = SafeMeshColors.White,
                                ),
                                modifier = Modifier.weight(1f),
                            ) {
                                if (isSavingProfile) {
                                    CircularProgressIndicator(
                                        color = SafeMeshColors.White,
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Text("Save Profile")
                                }
                            }
                        }
                    } else if (citizenProfile != null) {
                        Text(
                            text = "Name: ${citizenProfile.fullName.ifBlank { "Not set" }}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "Phone: ${citizenProfile.phoneNumber ?: "Not set"}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "Emergency Notes: ${citizenProfile.emergencyNotes ?: "None"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.TextSecondary,
                        )
                    }
                }
            }

            Card(
                shape = SafeMeshShapes.CardShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(SafeMeshSpacing.Xl),
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                ) {
                    Text(
                        text = "Emergency Contacts",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    StatusBadgeRow(
                        label = "Configured Contacts",
                        value = emergencyContactsCount?.let {
                            "$it / ${ProfileContactsRepository.MAX_CONTACTS}"
                        } ?: "Unknown",
                        isPositive = (emergencyContactsCount ?: 0) > 0,
                    )
                    Text(
                        text = "Add up to 5 trusted emergency contacts in priority order.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                    Spacer(modifier = Modifier.height(SafeMeshSpacing.Xs))
                    Button(
                        onClick = onOpenEmergencyContacts,
                        enabled = !isBusy && !isSavingProfile,
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.PrimaryBlue,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Manage Emergency Contacts", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            Card(
                shape = SafeMeshShapes.CardShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(SafeMeshSpacing.Xl),
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                ) {
                    Text(
                        text = "Safety PIN",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    val pinConfigured = safetyPinStatus?.hasSafetyPin == true
                    StatusBadgeRow(
                        label = "Status",
                        value = when (safetyPinStatus) {
                            null -> "Unknown"
                            else -> if (pinConfigured) "Configured" else "Not configured"
                        },
                        isPositive = pinConfigured,
                    )
                    Text(
                        text = "Required for cancelling active SOS alerts. Verified exclusively on the server.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                    Spacer(modifier = Modifier.height(SafeMeshSpacing.Xs))
                    Button(
                        onClick = onOpenSafetyPinSetup,
                        enabled = !isBusy,
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.PrimaryBlue,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = if (pinConfigured) "Change Safety PIN" else "Set Up Safety PIN",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }

            Card(
                shape = SafeMeshShapes.CardShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(SafeMeshSpacing.Xl),
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                ) {
                    Text(
                        text = "Notifications & Device Registration",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    StatusBadgeRow(
                        label = "Notifications",
                        value = if (hasNotificationPermission) "Granted" else "Permission needed",
                        isPositive = hasNotificationPermission,
                    )
                    StatusBadgeRow(
                        label = "SIM SMS Fallback",
                        value = when {
                            hasSmsPermission -> "Granted"
                            smsPermissionDenied -> "Unavailable (denied)"
                            else -> "Permission needed"
                        },
                        isPositive = hasSmsPermission,
                    )
                    if (!hasSmsPermission) {
                        Text(
                            text = "Grant SMS permission so SafeMesh can send emergency fallback texts through your SIM to SMS-enabled contacts during an SOS.",
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.TextSecondary,
                        )
                    }
                    Text(
                        text = "Channel: ${SafeMeshNotificationManager.SOS_CHANNEL_ID}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "FCM Token: ${if (hasFcmToken) "Available locally" else "Pending"}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    val syncLabel = when (deviceSyncStatus) {
                        is DeviceSyncStatus.Synced ->
                            if (deviceSyncStatus.rotatedToken) "Registered (rotated token)" else "Registered"
                        DeviceSyncStatus.TokenPending -> "Waiting for token"
                        is DeviceSyncStatus.RetryNeeded -> deviceSyncStatus.message
                        null -> "Checking..."
                    }
                    Text(
                        text = "Device Sync: $syncLabel",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
                OutlinedButton(
                    onClick = onRequestPermission,
                    enabled = !isBusy,
                    shape = SafeMeshShapes.ButtonShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Grant Notification Permission", color = SafeMeshColors.PrimaryBlue)
                }
            }

            if (!hasSmsPermission) {
                OutlinedButton(
                    onClick = onRequestSmsPermission,
                    enabled = !isBusy,
                    shape = SafeMeshShapes.ButtonShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Grant SMS Permission", color = SafeMeshColors.PrimaryBlue)
                }
            }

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

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Sm))

            Button(
                onClick = onSignOut,
                enabled = !isBusy,
                shape = SafeMeshShapes.ButtonShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SafeMeshColors.EmergencyRed,
                    contentColor = SafeMeshColors.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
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
    }
}

@Composable
internal fun SubScreenTopBar(
    title: String,
    onBack: () -> Unit,
) {
    SafeMeshTopBar(
        title = title,
        onBack = onBack,
    )
}

@Composable
private fun StatusBadgeRow(
    label: String,
    value: String,
    isPositive: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodySmall)
        Surface(
            shape = SafeMeshShapes.PillShape,
            color = if (isPositive) SafeMeshColors.SafeGreenSoft else SafeMeshColors.WarningSurface,
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                color = if (isPositive) SafeMeshColors.SafeGreen else SafeMeshColors.WarningText,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}
