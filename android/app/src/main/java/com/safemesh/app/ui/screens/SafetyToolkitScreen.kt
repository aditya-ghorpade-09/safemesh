package com.safemesh.app.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.safemesh.app.R
import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.safetytoolkit.SafetyToolkitContent
import com.safemesh.app.safetytoolkit.SafetyToolkitShareFormatter
import com.safemesh.app.safetytoolkit.SafetyToolkitUiState
import com.safemesh.app.ui.components.SafeMeshFeedbackBanner
import com.safemesh.app.ui.components.SafeMeshStatusTone
import com.safemesh.app.ui.components.SafeMeshTopBar
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing

@Composable
fun SafetyToolkitScreen(
    uiState: SafetyToolkitUiState,
    emergencyContacts: List<EmergencyContact>,
    isLoadingContacts: Boolean,
    onBack: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onShareLocationClick: () -> Unit,
    onShareSheetLaunched: () -> Unit,
    onActionError: (String) -> Unit,
    onToggleChecklistItem: (String) -> Unit,
    onManageContacts: () -> Unit,
) {
    val context = LocalContext.current
    val tips = remember { SafetyToolkitContent.practicalSafetyTips() }

    LaunchedEffect(uiState.pendingShareMessage) {
        val message = uiState.pendingShareMessage ?: return@LaunchedEffect
        val opened = openLocationSharesheet(context, message)
        if (opened) {
            onShareSheetLaunched()
        } else {
            onActionError("No sharing application is available on this device.")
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
                title = "Safety Toolkit",
                subtitle = "Emergency calls, live share & contacts",
                onBack = onBack,
            )

            if (!uiState.actionErrorMessage.isNullOrBlank()) {
                SafeMeshFeedbackBanner(
                    message = uiState.actionErrorMessage,
                    tone = SafeMeshStatusTone.DANGER,
                )
            }

            // A. Prominent Emergency Call Card
            Card(
                shape = SafeMeshShapes.CardShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.ErrorSurface),
                border = BorderStroke(1.5.dp, SafeMeshColors.EmergencyRed),
                elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(SafeMeshSpacing.Xl),
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_emergency_phone),
                            contentDescription = "Emergency Call",
                            tint = SafeMeshColors.EmergencyRed,
                            modifier = Modifier.size(24.dp),
                        )
                        Text(
                            text = "Emergency Services (112)",
                            style = MaterialTheme.typography.titleMedium,
                            color = SafeMeshColors.EmergencyRed,
                        )
                    }
                    Text(
                        text = "Opens your phone dialer pre-filled with the selected helpline. Calls are never placed automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextPrimary,
                    )
                    Button(
                        onClick = {
                            if (!openPhoneDialer(context, SafetyToolkitShareFormatter.EMERGENCY_CALL_NUMBER)) {
                                onActionError("No phone dialer application is available on this device.")
                            }
                        },
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.EmergencyRed,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                    ) {
                        Text(
                            text = "Emergency Call 112",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }

                    val quickHelplines = remember {
                        SafetyToolkitContent.emergencyDialPresets().filter {
                            it.number != SafetyToolkitShareFormatter.EMERGENCY_CALL_NUMBER
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                    ) {
                        quickHelplines.forEach { preset ->
                            OutlinedButton(
                                onClick = {
                                    if (!openPhoneDialer(context, preset.number)) {
                                        onActionError("No phone dialer application is available for ${preset.label} (${preset.number}).")
                                    }
                                },
                                shape = SafeMeshShapes.ButtonShape,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = "${preset.label}\n${preset.number}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = SafeMeshColors.EmergencyRed,
                                )
                            }
                        }
                    }
                }
            }

            // B. Share My Location Card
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
                        text = "Share My Location",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Captures your real GPS coordinates and generates a Google Maps link to send via WhatsApp, SMS, or any app.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )

                    if (!uiState.hasLocationPermission) {
                        Surface(
                            shape = SafeMeshShapes.ButtonShape,
                            color = SafeMeshColors.WarningSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (uiState.locationPermissionDenied) {
                                    "Location permission was denied. Grant permission to capture and share your real coordinates."
                                } else {
                                    "Location permission is required to read your coordinates."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.WarningText,
                                modifier = Modifier.padding(SafeMeshSpacing.Md),
                            )
                        }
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
                    } else {
                        Button(
                            onClick = onShareLocationClick,
                            enabled = !uiState.isCapturingLocation,
                            shape = SafeMeshShapes.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SafeMeshColors.PrimaryBlue,
                                contentColor = SafeMeshColors.White,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                        ) {
                            if (uiState.isCapturingLocation) {
                                CircularProgressIndicator(
                                    color = SafeMeshColors.White,
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text("Share Current Location", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }

                    if (!uiState.locationErrorMessage.isNullOrBlank()) {
                        Surface(
                            shape = SafeMeshShapes.ButtonShape,
                            color = SafeMeshColors.ErrorSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = uiState.locationErrorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.ErrorText,
                                modifier = Modifier.padding(SafeMeshSpacing.Md),
                            )
                        }
                    } else if (!uiState.locationStatusMessage.isNullOrBlank()) {
                        Surface(
                            shape = SafeMeshShapes.ButtonShape,
                            color = SafeMeshColors.SafeGreenSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = uiState.locationStatusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.SafeGreen,
                                modifier = Modifier.padding(SafeMeshSpacing.Md),
                            )
                        }
                    }
                }
            }

            // C. Emergency Contacts Quick Call Card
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
                            text = "Emergency Contacts",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        TextButton(onClick = onManageContacts) {
                            Text("Manage", color = SafeMeshColors.PrimaryBlue)
                        }
                    }

                    when {
                        isLoadingContacts && emergencyContacts.isEmpty() -> {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CircularProgressIndicator(
                                    color = SafeMeshColors.PrimaryBlue,
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Text("Loading emergency contacts...", style = MaterialTheme.typography.bodySmall)
                            }
                        }

                        emergencyContacts.isEmpty() -> {
                            Text(
                                text = "No emergency contacts saved yet. Add trusted contacts so you can dial them quickly here.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                            )
                            OutlinedButton(
                                onClick = onManageContacts,
                                shape = SafeMeshShapes.ButtonShape,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Manage Emergency Contacts", color = SafeMeshColors.PrimaryBlue)
                            }
                        }

                        else -> {
                            Column(verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm)) {
                                emergencyContacts.forEach { contact ->
                                    Surface(
                                        shape = SafeMeshShapes.ButtonShape,
                                        color = SafeMeshColors.MainBackground,
                                        border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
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
                                            ) {
                                                Text(
                                                    text = contact.name,
                                                    style = MaterialTheme.typography.titleSmall,
                                                )
                                                val subtitle = listOfNotNull(
                                                    contact.relationship?.takeIf { it.isNotBlank() },
                                                    contact.phoneNumber,
                                                ).joinToString(" · ")
                                                Text(
                                                    text = subtitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = SafeMeshColors.TextSecondary,
                                                )
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    val dialable = SafetyToolkitShareFormatter.sanitizeDialNumber(contact.phoneNumber)
                                                    if (dialable == null || !openPhoneDialer(context, dialable)) {
                                                        onActionError("Unable to open phone dialer for ${contact.name}.")
                                                    }
                                                },
                                                shape = SafeMeshShapes.ButtonShape,
                                            ) {
                                                Text("Call", color = SafeMeshColors.PrimaryBlue)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // D. Offline Safety Checklist Card
            Card(
                shape = SafeMeshShapes.CardShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val checkedCount = uiState.checklist.count { it.checked }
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
                            text = "Safety Checklist",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = "$checkedCount/${uiState.checklist.size} ready",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (checkedCount == uiState.checklist.size) SafeMeshColors.SafeGreen else SafeMeshColors.TextSecondary,
                        )
                    }

                    uiState.checklist.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleChecklistItem(item.id) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = item.checked,
                                onCheckedChange = { onToggleChecklistItem(item.id) },
                            )
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = SafeMeshColors.TextPrimary,
                            )
                        }
                    }
                }
            }

            // E. Offline Safety Tips Card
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
                        text = "Safety Tips",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    tips.forEach { tip ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = tip.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = SafeMeshColors.TextPrimary,
                            )
                            Text(
                                text = tip.summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Lg))
        }
    }
}

private fun openPhoneDialer(context: Context, phoneNumber: String): Boolean {
    val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phoneNumber")).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

private fun openLocationSharesheet(context: Context, shareMessage: String): Boolean {
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, shareMessage)
    }
    val chooser = Intent.createChooser(sendIntent, "Share My Location").apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(chooser)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
