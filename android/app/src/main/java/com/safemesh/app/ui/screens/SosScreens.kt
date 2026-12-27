package com.safemesh.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.safemesh.app.R
import com.safemesh.app.data.GuardianResponseUiState
import com.safemesh.app.data.SosConfirmationCountdownReducer
import com.safemesh.app.data.SosConfirmationCountdownState
import com.safemesh.app.data.SosDispatchResult
import com.safemesh.app.sms.SmsFallbackSummary
import com.safemesh.app.sms.SmsSyncStatus
import com.safemesh.app.ui.components.SafeMeshCard
import com.safemesh.app.ui.components.SafeMeshDisplayFormatters
import com.safemesh.app.ui.components.SafeMeshFeedbackBanner
import com.safemesh.app.ui.components.SafeMeshIconRow
import com.safemesh.app.ui.components.SafeMeshStaggeredSection
import com.safemesh.app.ui.components.SafeMeshStatusPill
import com.safemesh.app.ui.components.SafeMeshStatusTone
import com.safemesh.app.ui.components.rememberReducedMotionEnabled
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing
import kotlinx.coroutines.delay

@Composable
fun SosConfirmationScreen(
    hasLocationPermission: Boolean,
    isAwaitingLocationPermission: Boolean,
    locationPermissionDenied: Boolean,
    hasSmsPermission: Boolean = true,
    smsPermissionDenied: Boolean = false,
    isDispatching: Boolean,
    onRequestLocationPermission: () -> Unit,
    onRequestSmsPermission: () -> Unit = {},
    onConfirmDispatchNow: () -> Unit,
    onCancelBeforeDispatch: () -> Unit,
) {
    var secondsRemaining by rememberSaveable {
        mutableIntStateOf(SosConfirmationCountdownState.DEFAULT_COUNTDOWN_SECONDS)
    }
    var hasRequestedPermission by rememberSaveable { mutableStateOf(false) }
    var hasDispatched by rememberSaveable { mutableStateOf(false) }

    val countdownState = SosConfirmationCountdownState(
        secondsRemaining = secondsRemaining,
        isAwaitingPermission = isAwaitingLocationPermission,
        hasRequestedPermission = hasRequestedPermission,
        permissionDeniedNotice = locationPermissionDenied && !hasLocationPermission,
        dispatchTriggered = hasDispatched || isDispatching,
    )

    // Request runtime location permission once on entry when missing (without restarting countdown).
    LaunchedEffect(hasLocationPermission, hasRequestedPermission) {
        if (!hasLocationPermission && !hasRequestedPermission && !isAwaitingLocationPermission) {
            hasRequestedPermission = true
            onRequestLocationPermission()
        }
    }

    // Countdown pauses cleanly while location permission dialog is open and resumes upon result.
    LaunchedEffect(isAwaitingLocationPermission, isDispatching, hasDispatched, hasLocationPermission, hasRequestedPermission) {
        if (isAwaitingLocationPermission || isDispatching || hasDispatched) {
            return@LaunchedEffect
        }
        if (!hasLocationPermission && !hasRequestedPermission) {
            return@LaunchedEffect
        }
        while (secondsRemaining > 0 && !isAwaitingLocationPermission && !isDispatching && !hasDispatched) {
            delay(1_000L)
            if (isAwaitingLocationPermission || isDispatching || hasDispatched) {
                break
            }
            val currentSnapshot = SosConfirmationCountdownState(
                secondsRemaining = secondsRemaining,
                isAwaitingPermission = isAwaitingLocationPermission,
                hasRequestedPermission = hasRequestedPermission,
                permissionDeniedNotice = locationPermissionDenied && !hasLocationPermission,
                dispatchTriggered = hasDispatched || isDispatching,
            )
            val (nextState, shouldDispatch) = SosConfirmationCountdownReducer.onSecondTick(currentSnapshot)
            secondsRemaining = nextState.secondsRemaining
            if (shouldDispatch) {
                hasDispatched = true
                onConfirmDispatchNow()
                break
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SafeMeshColors.MainBackground),
        contentAlignment = Alignment.Center,
    ) {
        val maxContentWidth = if (maxWidth > 600.dp) 520.dp else maxWidth
        Column(
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = SafeMeshSpacing.Xl, vertical = SafeMeshSpacing.Section),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Xl),
        ) {
            Surface(
                shape = CircleShape,
                color = SafeMeshColors.EmergencyRedRingMiddle,
                modifier = Modifier.size(128.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isDispatching || hasDispatched) {
                        CircularProgressIndicator(
                            color = SafeMeshColors.EmergencyRed,
                            modifier = Modifier.size(44.dp),
                            strokeWidth = 4.dp,
                        )
                    } else {
                        Text(
                            text = "$secondsRemaining",
                            fontSize = 46.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = SafeMeshColors.EmergencyRed,
                        )
                    }
                }
            }

            SafeMeshCard(
                containerColor = SafeMeshColors.CardSurface,
                borderColor = SafeMeshColors.EmergencyRed.copy(alpha = 0.45f),
            ) {
                Text(
                    text = when {
                        isAwaitingLocationPermission -> "Waiting for Location Permission"
                        isDispatching || hasDispatched -> "Sending SOS Alert..."
                        else -> "Confirm Emergency SOS"
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(
                    text = when {
                        isAwaitingLocationPermission ->
                            "Countdown paused at $secondsRemaining seconds while you answer the location prompt."
                        hasLocationPermission ->
                            "Your live GPS location will be shared automatically when the countdown finishes."
                        countdownState.permissionDeniedNotice ->
                            "Location access was denied. SOS can still be sent without GPS coordinates, or grant permission below."
                        else ->
                            "Location permission is not enabled. SOS can still dispatch without coordinates."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = SafeMeshColors.TextSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (!hasLocationPermission) {
                OutlinedButton(
                    onClick = {
                        hasRequestedPermission = true
                        onRequestLocationPermission()
                    },
                    enabled = !isDispatching && !hasDispatched && !isAwaitingLocationPermission,
                    shape = SafeMeshShapes.ButtonShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                ) {
                    Text("Allow Location Permission", color = SafeMeshColors.PrimaryBlue)
                }
            }

            if (!hasSmsPermission) {
                SafeMeshFeedbackBanner(
                    message = if (smsPermissionDenied) {
                        "SIM SMS fallback is unavailable because SMS permission was denied. SOS will still dispatch normally."
                    } else {
                        "Optional: allow SMS permission so your phone can send emergency fallback texts."
                    },
                    tone = SafeMeshStatusTone.WARNING,
                    actionLabel = if (isDispatching || hasDispatched) null else "Allow SMS",
                    onAction = onRequestSmsPermission,
                )
            }

            Button(
                onClick = {
                    val (nextState, shouldDispatch) = SosConfirmationCountdownReducer.requestManualDispatchNow(countdownState)
                    hasDispatched = nextState.dispatchTriggered
                    if (shouldDispatch) {
                        onConfirmDispatchNow()
                    }
                },
                enabled = !isDispatching && !hasDispatched && !isAwaitingLocationPermission,
                shape = SafeMeshShapes.ButtonShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SafeMeshColors.EmergencyRed,
                    contentColor = SafeMeshColors.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
            ) {
                if (isDispatching || hasDispatched) {
                    CircularProgressIndicator(
                        color = SafeMeshColors.White,
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text("Send SOS Now", style = MaterialTheme.typography.labelLarge)
                }
            }

            OutlinedButton(
                onClick = onCancelBeforeDispatch,
                enabled = !isDispatching && !hasDispatched,
                shape = SafeMeshShapes.ButtonShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
            ) {
                Text("Cancel", color = SafeMeshColors.TextPrimary)
            }
        }
    }
}

@Composable
fun SosActiveScreen(
    isLoading: Boolean,
    dispatchResult: SosDispatchResult.Active?,
    dispatchError: String?,
    locationStatusNotice: String?,
    cancelPinError: String?,
    isCancelling: Boolean,
    wasCancelledMessage: String?,
    guardianResponseState: GuardianResponseUiState = GuardianResponseUiState(),
    hasSmsPermission: Boolean = true,
    smsPermissionDenied: Boolean = false,
    smsFallbackSummary: SmsFallbackSummary? = null,
    autoCallStatusMessage: String? = null,
    onRequestSmsPermission: () -> Unit = {},
    onRetryDispatch: () -> Unit,
    onSubmitCancelPin: (String) -> Unit,
    onBackToHome: () -> Unit,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    var showPinPrompt by remember { mutableStateOf(false) }
    var pinInput by remember { mutableStateOf("") }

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
            when {
                wasCancelledMessage != null -> {
                    SosCancelledConfirmationCard(
                        confirmationMessage = wasCancelledMessage,
                        onBackToHome = onBackToHome,
                    )
                }

                isLoading -> {
                    SafeMeshCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = SafeMeshSpacing.Xl),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Lg),
                        ) {
                            CircularProgressIndicator(
                                color = SafeMeshColors.EmergencyRed,
                                modifier = Modifier.size(40.dp),
                            )
                            Text(
                                text = "Activating Emergency SOS...",
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                text = "Capturing your location and alerting emergency contacts and nearby Guardians.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }

                dispatchError != null && dispatchResult == null -> {
                    SafeMeshCard(
                        containerColor = SafeMeshColors.ErrorSurface,
                        borderColor = SafeMeshColors.EmergencyRed,
                    ) {
                        Text(
                            text = "Unable to Send SOS Alert",
                            style = MaterialTheme.typography.titleLarge,
                            color = SafeMeshColors.ErrorText,
                        )
                        Text(
                            text = dispatchError,
                            style = MaterialTheme.typography.bodyMedium,
                            color = SafeMeshColors.ErrorText,
                        )
                        if (!locationStatusNotice.isNullOrBlank()) {
                            Text(
                                text = locationStatusNotice,
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextPrimary,
                            )
                        }
                    }

                    Button(
                        onClick = onRetryDispatch,
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.EmergencyRed,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                    ) {
                        Text("Retry SOS Alert", style = MaterialTheme.typography.labelLarge)
                    }

                    OutlinedButton(
                        onClick = onBackToHome,
                        shape = SafeMeshShapes.ButtonShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text("Back to Home", color = SafeMeshColors.TextPrimary)
                    }
                }

                dispatchResult != null -> {
                    val incident = dispatchResult.incident

                    // 1. Prominent SOS Active Hero Card
                    SafeMeshStaggeredSection(index = 0) {
                        Card(
                            shape = SafeMeshShapes.CardShape,
                            colors = CardDefaults.cardColors(containerColor = SafeMeshColors.EmergencyRed),
                            elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(SafeMeshSpacing.Xl),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(50.dp)
                                        .clip(CircleShape)
                                        .background(SafeMeshColors.White.copy(alpha = 0.2f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_emergency_phone),
                                        contentDescription = "SOS Active",
                                        tint = SafeMeshColors.White,
                                        modifier = Modifier.size(26.dp),
                                    )
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                                    ) {
                                        Text(
                                            text = "SOS Active",
                                            style = MaterialTheme.typography.titleLarge,
                                            color = SafeMeshColors.White,
                                        )
                                        Surface(
                                            shape = SafeMeshShapes.PillShape,
                                            color = SafeMeshColors.White.copy(alpha = 0.22f),
                                        ) {
                                            Text(
                                                text = "Live",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = SafeMeshColors.White,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    Text(
                                        text = buildString {
                                            append(SafeMeshDisplayFormatters.formatTriggerSource(incident.triggerSource))
                                            append(" · Started ")
                                            append(
                                                SafeMeshDisplayFormatters.formatRelativeTime(incident.triggeredAt)
                                                    .replaceFirstChar { it.lowercase() },
                                            )
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = SafeMeshColors.White.copy(alpha = 0.92f),
                                    )
                                }
                            }
                        }
                    }

                    // 2. Live Location Sharing Card
                    SafeMeshStaggeredSection(index = 1) {
                        SafeMeshCard {
                            val locTone = when (incident.locationStatus) {
                                "live_gps" -> SafeMeshStatusTone.SUCCESS
                                "last_known" -> SafeMeshStatusTone.WARNING
                                else -> SafeMeshStatusTone.DANGER
                            }
                            val locSubtitle = buildString {
                                append(SafeMeshDisplayFormatters.formatSosLocationSummary(incident.locationStatus))
                                if (!incident.initialLocationRecordedAt.isNullOrBlank()) {
                                    append(" · ")
                                    append(
                                        SafeMeshDisplayFormatters.formatRelativeTime(
                                            incident.initialLocationRecordedAt,
                                        ),
                                    )
                                }
                            }
                            SafeMeshIconRow(
                                iconRes = R.drawable.ic_safe_route,
                                iconTint = SafeMeshColors.PrimaryBlue,
                                iconBg = SafeMeshColors.PrimaryBlueSoft,
                                title = "Live Location Sharing",
                                subtitle = locSubtitle,
                                statusPill = {
                                    SafeMeshStatusPill(
                                        label = when (incident.locationStatus) {
                                            "live_gps" -> "Live GPS"
                                            "last_known" -> "Last Known"
                                            else -> "Unavailable"
                                        },
                                        tone = locTone,
                                        livePulse = incident.locationStatus == "live_gps",
                                    )
                                },
                            )
                            if (!locationStatusNotice.isNullOrBlank()) {
                                Text(
                                    text = locationStatusNotice,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SafeMeshColors.TextSecondary,
                                )
                            }
                        }
                    }

                    // 3. Nearby Guardians Card
                    SafeMeshStaggeredSection(index = 2) {
                        SafeMeshCard {
                            val guardianCount = dispatchResult.notifiedGuardianCount
                            val guardianSubtitle = if (guardianCount > 0) {
                                "$guardianCount nearby Guardian${if (guardianCount == 1) " has" else "s have"} been alerted within 100m."
                            } else {
                                "No available Guardians were within 100m when SOS started."
                            }
                            SafeMeshIconRow(
                                iconRes = R.drawable.ic_nearby_guardian,
                                iconTint = SafeMeshColors.SafeGreen,
                                iconBg = SafeMeshColors.SafeGreenSoft,
                                title = "Nearby Guardians",
                                subtitle = guardianSubtitle,
                                statusPill = {
                                    SafeMeshStatusPill(
                                        label = if (guardianCount > 0) "$guardianCount Alerted" else "None Nearby",
                                        tone = if (guardianCount > 0) SafeMeshStatusTone.SUCCESS else SafeMeshStatusTone.NEUTRAL,
                                    )
                                },
                            )
                            if (dispatchResult.partialFailure && dispatchResult.warnings.isNotEmpty()) {
                                Text(
                                    text = "Some background alert notifications encountered delays. Your SOS remains active.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SafeMeshColors.WarningText,
                                )
                            }
                        }
                    }

                    // 3.5. Community Guardian Response Card
                    SafeMeshStaggeredSection(index = 3) {
                        CommunityGuardianResponseCard(
                            state = guardianResponseState,
                            reducedMotion = reducedMotion,
                        )
                    }

                    // 4. Emergency Contact SMS + Auto-Call Card
                    SafeMeshStaggeredSection(index = 4) {
                        SafeMeshCard {
                            Text(
                                text = "Emergency Contact Outreach",
                                style = MaterialTheme.typography.titleMedium,
                            )

                            val smsNote = smsFallbackSummary?.availabilityNote
                            val smsSubtitle = when {
                                !smsNote.isNullOrBlank() -> smsNote
                                !hasSmsPermission -> if (smsPermissionDenied) {
                                    "Unavailable: SMS permission denied."
                                } else {
                                    "Unavailable until SMS permission is granted."
                                }
                                smsFallbackSummary == null -> "Preparing emergency SMS fallback..."
                                smsFallbackSummary.contactStatuses.isEmpty() ->
                                    "No SMS-enabled contacts configured."
                                else -> "Sending SIM emergency text messages"
                            }
                            SafeMeshIconRow(
                                iconRes = R.drawable.ic_emergency_phone,
                                iconTint = SafeMeshColors.PrimaryBlue,
                                iconBg = SafeMeshColors.PrimaryBlueSoft,
                                title = "Emergency SMS Fallback",
                                subtitle = smsSubtitle,
                                statusPill = {
                                    val anySent = smsFallbackSummary?.contactStatuses?.any {
                                        it.status == SmsSyncStatus.SENT ||
                                            it.status == SmsSyncStatus.DELIVERED ||
                                            it.status == SmsSyncStatus.ATTEMPTED
                                    } == true
                                    SafeMeshStatusPill(
                                        label = when {
                                            !hasSmsPermission -> "Blocked"
                                            anySent -> "Active"
                                            else -> "Standby"
                                        },
                                        tone = when {
                                            !hasSmsPermission -> SafeMeshStatusTone.WARNING
                                            anySent -> SafeMeshStatusTone.SUCCESS
                                            else -> SafeMeshStatusTone.NEUTRAL
                                        },
                                    )
                                },
                            )

                            smsFallbackSummary?.contactStatuses?.forEach { entry ->
                                val (statusLabel, tone) = when (entry.status) {
                                    SmsSyncStatus.ATTEMPTED -> "Submitted" to SafeMeshStatusTone.INFO
                                    SmsSyncStatus.SENT -> "Sent" to SafeMeshStatusTone.SUCCESS
                                    SmsSyncStatus.DELIVERED -> "Delivered" to SafeMeshStatusTone.SUCCESS
                                    SmsSyncStatus.FAILED -> (entry.errorMessage ?: "Failed") to SafeMeshStatusTone.DANGER
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = entry.contactName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = SafeMeshColors.TextPrimary,
                                    )
                                    SafeMeshStatusPill(label = statusLabel, tone = tone)
                                }
                            }

                            if (!hasSmsPermission) {
                                TextButton(onClick = onRequestSmsPermission) {
                                    Text("Grant SMS Permission", color = SafeMeshColors.PrimaryBlue)
                                }
                            }

                            if (!autoCallStatusMessage.isNullOrBlank()) {
                                HorizontalDivider(color = SafeMeshColors.CardBorder)
                                val callTone = when {
                                    autoCallStatusMessage.contains("initiated", ignoreCase = true) ->
                                        SafeMeshStatusTone.SUCCESS
                                    autoCallStatusMessage.contains("could not", ignoreCase = true) ||
                                        autoCallStatusMessage.contains("unavailable", ignoreCase = true) ->
                                        SafeMeshStatusTone.WARNING
                                    else -> SafeMeshStatusTone.NEUTRAL
                                }
                                SafeMeshIconRow(
                                    iconRes = R.drawable.ic_emergency_phone,
                                    iconTint = if (callTone == SafeMeshStatusTone.SUCCESS) SafeMeshColors.SafeGreen else SafeMeshColors.WarningText,
                                    iconBg = if (callTone == SafeMeshStatusTone.SUCCESS) SafeMeshColors.SafeGreenSoft else SafeMeshColors.WarningSurface,
                                    title = "Automatic Contact Call",
                                    subtitle = autoCallStatusMessage,
                                    statusPill = {
                                        SafeMeshStatusPill(
                                            label = if (callTone == SafeMeshStatusTone.SUCCESS) "Called" else "Notice",
                                            tone = callTone,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    // 5. Prominent Cancel SOS + Expandable Safety PIN Card
                    if (!showPinPrompt) {
                        Button(
                            onClick = { showPinPrompt = true },
                            enabled = !isCancelling,
                            shape = SafeMeshShapes.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SafeMeshColors.PrimaryBlue,
                                contentColor = SafeMeshColors.White,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp),
                        ) {
                            Text("Cancel SOS", style = MaterialTheme.typography.labelLarge)
                        }
                    }

                    AnimatedVisibility(
                        visible = showPinPrompt,
                        enter = if (reducedMotion) fadeIn(tween(1)) else fadeIn(tween(200)) + expandVertically(),
                        exit = if (reducedMotion) fadeOut(tween(1)) else fadeOut(tween(150)) + shrinkVertically(),
                    ) {
                        SafeMeshCard {
                            Text(
                                text = "Verify Safety PIN to Cancel SOS",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Enter your 4–6 digit Safety PIN to safely end this emergency alert.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                            )

                            OutlinedTextField(
                                value = pinInput,
                                onValueChange = { next ->
                                    if (next.length <= 6 && next.all { it.isDigit() }) {
                                        pinInput = next
                                    }
                                },
                                label = { Text("Safety PIN") },
                                singleLine = true,
                                enabled = !isCancelling,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            SafeMeshFeedbackBanner(
                                message = cancelPinError,
                                tone = SafeMeshStatusTone.DANGER,
                            )

                            Button(
                                onClick = {
                                    val enteredPin = pinInput
                                    pinInput = ""
                                    onSubmitCancelPin(enteredPin)
                                },
                                enabled = !isCancelling && pinInput.length in 4..6,
                                shape = SafeMeshShapes.ButtonShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SafeMeshColors.EmergencyRed,
                                    contentColor = SafeMeshColors.White,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp),
                            ) {
                                if (isCancelling) {
                                    CircularProgressIndicator(
                                        color = SafeMeshColors.White,
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Text("Confirm Cancel SOS", style = MaterialTheme.typography.labelLarge)
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    pinInput = ""
                                    showPinPrompt = false
                                },
                                enabled = !isCancelling,
                                shape = SafeMeshShapes.ButtonShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp),
                            ) {
                                Text("Keep SOS Active", color = SafeMeshColors.TextPrimary)
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = onBackToHome,
                        enabled = !isCancelling,
                        shape = SafeMeshShapes.ButtonShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text("Back to Home", color = SafeMeshColors.TextSecondary)
                    }
                }

                else -> {
                    SafeMeshCard {
                        Text(
                            text = "SOS Alert Ended",
                            style = MaterialTheme.typography.titleLarge,
                            color = SafeMeshColors.TextPrimary,
                        )
                        Text(
                            text = "No active SOS alert is open on your account right now.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = SafeMeshColors.TextSecondary,
                        )
                        Button(
                            onClick = onBackToHome,
                            shape = SafeMeshShapes.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SafeMeshColors.PrimaryBlue,
                                contentColor = SafeMeshColors.White,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                        ) {
                            Text("Back to Home", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SosCancelledConfirmationCard(
    confirmationMessage: String,
    onBackToHome: () -> Unit,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val badgeScale = remember { Animatable(if (reducedMotion) 1f else 0.72f) }

    LaunchedEffect(reducedMotion) {
        if (!reducedMotion) {
            badgeScale.animateTo(
                targetValue = 1f,
                animationSpec = spring(stiffness = 380f, dampingRatio = 0.65f),
            )
        }
    }

    SafeMeshCard(
        borderColor = SafeMeshColors.SafeGreen.copy(alpha = 0.55f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = SafeMeshSpacing.Md),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Lg),
        ) {
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .scale(badgeScale.value)
                    .clip(CircleShape)
                    .background(SafeMeshColors.SafeGreenSoft),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_shield_logo),
                    contentDescription = "SOS safely cancelled",
                    tint = SafeMeshColors.SafeGreen,
                    modifier = Modifier.size(38.dp),
                )
            }

            SafeMeshStatusPill(label = "All Clear", tone = SafeMeshStatusTone.SUCCESS)

            Text(
                text = "SOS Cancelled",
                style = MaterialTheme.typography.headlineMedium,
                color = SafeMeshColors.SafeGreen,
                textAlign = TextAlign.Center,
            )

            Text(
                text = confirmationMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = SafeMeshColors.TextSecondary,
                textAlign = TextAlign.Center,
            )

            Button(
                onClick = onBackToHome,
                shape = SafeMeshShapes.ButtonShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SafeMeshColors.PrimaryBlue,
                    contentColor = SafeMeshColors.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                Text("Return to Home", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun CommunityGuardianResponseCard(
    state: GuardianResponseUiState,
    reducedMotion: Boolean,
) {
    val count = state.acceptedCount
    val pillState = when {
        state.isInactive && count == null -> "Closed" to SafeMeshStatusTone.NEUTRAL
        count == null && state.isLoading -> "Checking" to SafeMeshStatusTone.INFO
        count == null && state.hasError -> "Unavailable" to SafeMeshStatusTone.WARNING
        count == 0 -> "Waiting" to SafeMeshStatusTone.NEUTRAL
        count == 1 -> "1 Responding" to SafeMeshStatusTone.SUCCESS
        count != null && count > 1 -> "$count Responding" to SafeMeshStatusTone.SUCCESS
        else -> "Checking" to SafeMeshStatusTone.INFO
    }
    val hasActiveResponders = !state.isInactive && (count ?: 0) > 0

    SafeMeshCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(SafeMeshShapes.IconBadgeShape)
                    .background(
                        if (hasActiveResponders) SafeMeshColors.SafeGreenSoft else SafeMeshColors.PrimaryBlueSoft,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_nearby_guardian),
                    contentDescription = "Community Guardian Response",
                    tint = if (hasActiveResponders) SafeMeshColors.SafeGreen else SafeMeshColors.PrimaryBlue,
                    modifier = Modifier.size(20.dp),
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Community Guardian Response",
                    style = MaterialTheme.typography.titleSmall,
                    color = SafeMeshColors.TextPrimary,
                )
                AnimatedContent(
                    targetState = state.primaryStatusMessage(),
                    transitionSpec = {
                        if (reducedMotion) {
                            fadeIn(snap()) togetherWith fadeOut(snap())
                        } else {
                            (fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 4 }) togetherWith
                                (fadeOut(tween(140)) + slideOutVertically(tween(140)) { -it / 4 })
                        }
                    },
                    label = "guardianResponseMessage",
                ) { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )
                }
            }

            AnimatedContent(
                targetState = pillState,
                transitionSpec = {
                    if (reducedMotion) {
                        fadeIn(snap()) togetherWith fadeOut(snap())
                    } else {
                        (fadeIn(tween(180)) + slideInVertically(tween(180)) { -it / 3 }) togetherWith
                            (fadeOut(tween(140)) + slideOutVertically(tween(140)) { it / 3 })
                    }
                },
                label = "guardianResponsePill",
            ) { (label, tone) ->
                SafeMeshStatusPill(
                    label = label,
                    tone = tone,
                    livePulse = hasActiveResponders,
                )
            }
        }

        if (count != null && state.hasError && !state.isInactive) {
            Text(
                text = "Unable to refresh right now — showing last known count.",
                style = MaterialTheme.typography.bodySmall,
                color = SafeMeshColors.TextSecondary,
            )
        }
    }
}
