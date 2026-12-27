package com.safemesh.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.safemesh.app.data.SafeTimer
import com.safemesh.app.data.SafeTimerClock
import com.safemesh.app.data.SafeTimerIncidentConflict
import com.safemesh.app.data.SafeTimerPinPrerequisite
import com.safemesh.app.data.SafeTimerStatus
import com.safemesh.app.data.SosIncident
import com.safemesh.app.safetimer.SafeTimerPresets
import com.safemesh.app.safetimer.SafeTimerUiState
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
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SafeTimerScreen(
    uiState: SafeTimerUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onStartTimer: (durationSeconds: Int) -> Unit,
    onExtendTimer: (extraSeconds: Int) -> Unit,
    onOpenCancelPin: () -> Unit,
    onDismissCancelPin: () -> Unit,
    onSubmitCancelPin: (String) -> Unit,
    onCountdownReachedZero: () -> Unit,
    onOpenSafetyPinSetup: () -> Unit,
    onOpenExactAlarmSettings: () -> Unit,
    onOpenActiveSos: () -> Unit,
) {
    var selectedPresetMinutes by remember { mutableStateOf<Int?>(15) }
    var customMinutesText by remember { mutableStateOf("") }
    var customInputError by remember { mutableStateOf<String?>(null) }
    var pinInput by remember { mutableStateOf("") }
    var wallClockNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // Clear transient PIN field on screen disposal or when cancel dialog hides
    DisposableEffect(Unit) {
        onDispose {
            pinInput = ""
        }
    }
    LaunchedEffect(uiState.showCancelPinEntry) {
        if (!uiState.showCancelPinEntry) {
            pinInput = ""
        }
    }

    val openTimer = uiState.openTimer
    val targetDeadlineIso = when (openTimer?.status) {
        SafeTimerStatus.ACTIVE -> openTimer.expiresAt
        SafeTimerStatus.EXPIRY_PENDING -> openTimer.pinWindowExpiresAt ?: openTimer.expiresAt
        else -> null
    }

    var notifiedZeroForDeadline by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(openTimer?.id, openTimer?.status, targetDeadlineIso, uiState.serverClockOffsetMs) {
        if (openTimer == null || targetDeadlineIso == null) {
            notifiedZeroForDeadline = null
            return@LaunchedEffect
        }
        while (true) {
            val nowMs = System.currentTimeMillis()
            wallClockNowMs = nowMs
            val remainingMs = SafeTimerClock.remainingMsUntilDeadline(
                deadlineIso = targetDeadlineIso,
                localNowMs = nowMs,
                serverClockOffsetMs = uiState.serverClockOffsetMs,
            )
            if (remainingMs != null && remainingMs <= 0L) {
                val key = "${openTimer.id}:${openTimer.status.wireValue}:$targetDeadlineIso"
                if (notifiedZeroForDeadline != key) {
                    notifiedZeroForDeadline = key
                    onCountdownReachedZero()
                }
                break
            }
            delay(1_000L)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SafeMeshColors.MainBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = SafeMeshSpacing.Xl, vertical = SafeMeshSpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Lg),
    ) {
        SafeMeshTopBar(
            title = "Safe Timer",
            subtitle = "Check-in countdown with silent PIN protection",
            onBack = onBack,
        )

        AnimatedVisibility(
            visible = !uiState.canScheduleExactAlarms || uiState.hasExactAlarmFallback,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            ExactAlarmWarningCard(
                onOpenExactAlarmSettings = onOpenExactAlarmSettings,
            )
        }

        SafeMeshFeedbackBanner(
            message = uiState.statusErrorMessage,
            tone = SafeMeshStatusTone.DANGER,
            actionLabel = if (!uiState.isLoading && !uiState.isSubmitting) "Refresh" else null,
            onAction = onRefresh,
        )

        SafeMeshFeedbackBanner(
            message = if (!uiState.cancelledConfirmationMessage.isNullOrBlank() && openTimer == null) {
                "Safe Timer Cancelled · ${uiState.cancelledConfirmationMessage}"
            } else {
                null
            },
            tone = SafeMeshStatusTone.SUCCESS,
        )

        if (openTimer == null && uiState.latestTimer?.status == SafeTimerStatus.TRIGGERED) {
            SafeMeshStaggeredSection(index = 0) {
                SafeTimerOutcomeCard(
                    latestTimer = uiState.latestTimer,
                    activeIncident = uiState.activeIncident,
                    conflict = uiState.conflict,
                    onOpenActiveSos = onOpenActiveSos,
                )
            }
        }

        if (uiState.isLoading && openTimer == null) {
            SafeMeshSkeletonCard(lines = 3)
        }

        when (openTimer?.status) {
            SafeTimerStatus.ACTIVE -> {
                val remainingMs = SafeTimerClock.remainingMsUntilDeadline(
                    deadlineIso = openTimer.expiresAt,
                    localNowMs = wallClockNowMs,
                    serverClockOffsetMs = uiState.serverClockOffsetMs,
                ) ?: 0L

                ActiveSafeTimerCard(
                    timer = openTimer,
                    remainingMs = remainingMs,
                    isBusy = uiState.isLoading || uiState.isSubmitting,
                    onExtendMinutes = { mins -> onExtendTimer(mins * 60) },
                    onOpenCancelPin = onOpenCancelPin,
                )
            }

            SafeTimerStatus.EXPIRY_PENDING -> {
                val remainingWindowMs = SafeTimerClock.remainingMsUntilDeadline(
                    deadlineIso = openTimer.pinWindowExpiresAt ?: openTimer.expiresAt,
                    localNowMs = wallClockNowMs,
                    serverClockOffsetMs = uiState.serverClockOffsetMs,
                ) ?: 0L

                ExpiryPendingSafeTimerCard(
                    timer = openTimer,
                    remainingWindowMs = remainingWindowMs,
                    canScheduleExactAlarms = uiState.canScheduleExactAlarms && !uiState.hasExactAlarmFallback,
                    isBusy = uiState.isLoading || uiState.isSubmitting,
                    onOpenCancelPin = onOpenCancelPin,
                )
            }

            else -> {
                PinPrerequisiteCard(
                    prerequisite = uiState.pinPrerequisite,
                    isBusy = uiState.isLoading || uiState.isSubmitting,
                    onOpenSafetyPinSetup = onOpenSafetyPinSetup,
                    onRetryCheck = onRefresh,
                )

                StartSafeTimerCard(
                    selectedPresetMinutes = selectedPresetMinutes,
                    customMinutesText = customMinutesText,
                    customInputError = customInputError,
                    canStart = uiState.pinPrerequisite is SafeTimerPinPrerequisite.Ready &&
                        !uiState.isLoading &&
                        !uiState.isSubmitting,
                    isSubmitting = uiState.isSubmitting,
                    onSelectPreset = { mins ->
                        selectedPresetMinutes = mins
                        customMinutesText = ""
                        customInputError = null
                    },
                    onCustomMinutesChange = { raw ->
                        if (raw.length <= 4 && raw.all { it.isDigit() }) {
                            customMinutesText = raw
                            if (raw.isNotEmpty()) {
                                selectedPresetMinutes = null
                            }
                            customInputError = null
                        }
                    },
                    onStart = {
                        val minutes = if (selectedPresetMinutes != null) {
                            selectedPresetMinutes
                        } else {
                            SafeTimerPresets.validateCustomMinutes(customMinutesText)
                        }
                        if (minutes == null) {
                            customInputError =
                                "Enter a custom duration between ${SafeTimerPresets.MIN_CUSTOM_MINUTES} and ${SafeTimerPresets.MAX_CUSTOM_MINUTES} minutes."
                        } else {
                            customInputError = null
                            onStartTimer(minutes * 60)
                        }
                    },
                )
            }
        }

        AnimatedVisibility(
            visible = openTimer != null && openTimer.status.isOpen && uiState.showCancelPinEntry,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            if (openTimer != null) {
                PinCancellationCard(
                    isExpiryPending = openTimer.status == SafeTimerStatus.EXPIRY_PENDING,
                    pinInput = pinInput,
                    isSubmitting = uiState.isSubmitting,
                    pinErrorMessage = uiState.pinErrorMessage,
                    rateLimitedUntil = uiState.pinRateLimitedUntil,
                    onPinChange = { next ->
                        if (next.length <= 6 && next.all { it.isDigit() }) {
                            pinInput = next
                        }
                    },
                    onSubmit = {
                        val submitted = pinInput
                        pinInput = ""
                        onSubmitCancelPin(submitted)
                    },
                    onDismiss = {
                        pinInput = ""
                        onDismissCancelPin()
                    },
                )
            }
        }

        Spacer(modifier = Modifier.height(SafeMeshSpacing.Lg))
    }
}

@Composable
private fun ExactAlarmWarningCard(
    onOpenExactAlarmSettings: () -> Unit,
) {
    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(containerColor = SafeMeshColors.WarningSurface),
        border = BorderStroke(1.dp, SafeMeshColors.WarningText),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
        ) {
            Text(
                text = "Exact Alarm Permission Off",
                style = MaterialTheme.typography.titleSmall,
                color = SafeMeshColors.WarningText,
            )
            Text(
                text = "This device does not currently allow exact alarms. Deadlines (including the 30-second PIN window) may be delayed when the app is in the background; exact 30-second automatic triggering cannot be guaranteed.",
                style = MaterialTheme.typography.bodySmall,
                color = SafeMeshColors.WarningText,
            )
            OutlinedButton(
                onClick = onOpenExactAlarmSettings,
                shape = SafeMeshShapes.ButtonShape,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Allow Exact Alarms in Settings", color = SafeMeshColors.WarningText)
            }
        }
    }
}

@Composable
private fun PinPrerequisiteCard(
    prerequisite: SafeTimerPinPrerequisite?,
    isBusy: Boolean,
    onOpenSafetyPinSetup: () -> Unit,
    onRetryCheck: () -> Unit,
) {
    when (prerequisite) {
        SafeTimerPinPrerequisite.PinNotConfigured -> {
            Card(
                shape = SafeMeshShapes.CardShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.WarningSurface),
                border = BorderStroke(1.dp, SafeMeshColors.WarningText),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(SafeMeshSpacing.Lg),
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                ) {
                    Text(
                        text = "Safety PIN Required",
                        style = MaterialTheme.typography.titleMedium,
                        color = SafeMeshColors.WarningText,
                    )
                    Text(
                        text = "Configure your 4–6 digit Safety PIN before starting a Safe Timer so you can cancel safely before an SOS alert is triggered.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.WarningText,
                    )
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
                        Text("Set Up Safety PIN")
                    }
                }
            }
        }
        is SafeTimerPinPrerequisite.CheckFailed -> {
            Card(
                shape = SafeMeshShapes.CardShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.ErrorSurface),
                border = BorderStroke(1.dp, SafeMeshColors.EmergencyRed),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(SafeMeshSpacing.Lg),
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                ) {
                    Text(
                        text = "Could Not Verify Safety PIN Status",
                        style = MaterialTheme.typography.titleSmall,
                        color = SafeMeshColors.ErrorText,
                    )
                    Text(
                        text = prerequisite.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.ErrorText,
                    )
                    OutlinedButton(
                        onClick = onRetryCheck,
                        enabled = !isBusy,
                        shape = SafeMeshShapes.ButtonShape,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Retry", color = SafeMeshColors.PrimaryBlue)
                    }
                }
            }
        }
        SafeTimerPinPrerequisite.Ready, null -> Unit
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StartSafeTimerCard(
    selectedPresetMinutes: Int?,
    customMinutesText: String,
    customInputError: String?,
    canStart: Boolean,
    isSubmitting: Boolean,
    onSelectPreset: (Int) -> Unit,
    onCustomMinutesChange: (String) -> Unit,
    onStart: () -> Unit,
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
                text = "Check-In Countdown",
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = "When the countdown expires, Safe Timer enters a silent 30-second PIN cancellation window (no vibration or sound). If you do not cancel with your Safety PIN in time, SafeMesh triggers an SOS alert.",
                style = MaterialTheme.typography.bodySmall,
                color = SafeMeshColors.TextSecondary,
            )

            Text(
                text = "Presets",
                style = MaterialTheme.typography.titleSmall,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
            ) {
                SafeTimerPresets.PRESET_MINUTES.forEach { mins ->
                    FilterChip(
                        selected = selectedPresetMinutes == mins,
                        onClick = { onSelectPreset(mins) },
                        label = { Text("$mins min") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = SafeMeshColors.PrimaryBlueSoft,
                            selectedLabelColor = SafeMeshColors.PrimaryBlue,
                        ),
                    )
                }
            }

            OutlinedTextField(
                value = customMinutesText,
                onValueChange = onCustomMinutesChange,
                label = { Text("Custom duration (minutes)") },
                placeholder = { Text("e.g. 20") },
                singleLine = true,
                enabled = !isSubmitting,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )

            if (!customInputError.isNullOrBlank()) {
                Text(
                    text = customInputError,
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.ErrorText,
                )
            }

            Button(
                onClick = onStart,
                enabled = canStart,
                shape = SafeMeshShapes.ButtonShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SafeMeshColors.PrimaryBlue,
                    contentColor = SafeMeshColors.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
            ) {
                if (isSubmitting) {
                    CircularProgressIndicator(
                        color = SafeMeshColors.White,
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text(
                        text = "Start Safe Timer",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveSafeTimerCard(
    timer: SafeTimer,
    remainingMs: Long,
    isBusy: Boolean,
    onExtendMinutes: (Int) -> Unit,
    onOpenCancelPin: () -> Unit,
) {
    SafeMeshCard(
        borderColor = SafeMeshColors.PrimaryBlue,
        borderWidth = 1.5.dp,
        elevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SafeMeshStatusPill(
                label = "Active",
                tone = SafeMeshStatusTone.INFO,
                livePulse = true,
            )
            Text(
                text = formatRemainingDuration(remainingMs),
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                color = SafeMeshColors.TextPrimary,
            )
        }

        Text(
            text = "Ends ${SafeMeshDisplayFormatters.formatRelativeTime(timer.expiresAt)}",
            style = MaterialTheme.typography.bodySmall,
            color = SafeMeshColors.TextSecondary,
        )
        if (timer.extensionCount > 0) {
            Text(
                text = "Extended ${timer.extensionCount} time${if (timer.extensionCount == 1) "" else "s"}",
                style = MaterialTheme.typography.bodySmall,
                color = SafeMeshColors.TextSecondary,
            )
        }

        Text(
            text = "At expiry, Safe Timer enters a silent 30-second PIN cancellation window before dispatching an SOS.",
            style = MaterialTheme.typography.bodySmall,
            color = SafeMeshColors.TextSecondary,
        )

        Text(
            text = "Extend while active",
            style = MaterialTheme.typography.titleSmall,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
        ) {
            SafeTimerPresets.EXTENSION_MINUTES.forEach { extraMins ->
                OutlinedButton(
                    onClick = { onExtendMinutes(extraMins) },
                    enabled = !isBusy,
                    shape = SafeMeshShapes.ButtonShape,
                ) {
                    Text("+$extraMins min", color = SafeMeshColors.PrimaryBlue)
                }
            }
        }

        Button(
            onClick = onOpenCancelPin,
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
            Text("Stop Early (PIN Required)", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun ExpiryPendingSafeTimerCard(
    timer: SafeTimer,
    remainingWindowMs: Long,
    canScheduleExactAlarms: Boolean,
    isBusy: Boolean,
    onOpenCancelPin: () -> Unit,
) {
    SafeMeshCard(
        containerColor = SafeMeshColors.ErrorSurface,
        borderColor = SafeMeshColors.EmergencyRed,
        borderWidth = 1.5.dp,
        elevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SafeMeshStatusPill(
                label = "PIN Window Active",
                tone = SafeMeshStatusTone.DANGER,
                livePulse = true,
            )
            Text(
                text = formatRemainingDuration(remainingWindowMs),
                fontSize = 30.sp,
                fontWeight = FontWeight.ExtraBold,
                color = SafeMeshColors.EmergencyRed,
            )
        }

        Text(
            text = "Silent 30-second cancellation window is active (started ${SafeMeshDisplayFormatters.formatRelativeTime(timer.expiresAt)}).",
            style = MaterialTheme.typography.bodySmall,
            color = SafeMeshColors.TextPrimary,
        )

        Text(
            text = "• Entering an incorrect Safety PIN triggers SOS immediately.\n• Failing to cancel before the deadline triggers SOS." +
                if (!canScheduleExactAlarms) {
                    "\n• Exact alarms are disabled on this device, so background auto-trigger timing may be delayed."
                } else {
                    ""
                },
            style = MaterialTheme.typography.bodySmall,
            color = SafeMeshColors.ErrorText,
        )

        Button(
            onClick = onOpenCancelPin,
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
            Text("Cancel with Safety PIN", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun PinCancellationCard(
    isExpiryPending: Boolean,
    pinInput: String,
    isSubmitting: Boolean,
    pinErrorMessage: String?,
    rateLimitedUntil: String?,
    onPinChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
        border = BorderStroke(1.dp, SafeMeshColors.EmergencyRed),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Xl),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
        ) {
            Text(
                text = if (isExpiryPending) "Enter Safety PIN Now" else "Stop Safe Timer",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = if (isExpiryPending) {
                    "Enter your 4–6 digit Safety PIN to cancel. An incorrect PIN triggers an SOS immediately."
                } else {
                    "Enter your 4–6 digit Safety PIN for server verification."
                },
                style = MaterialTheme.typography.bodySmall,
                color = SafeMeshColors.TextSecondary,
            )

            OutlinedTextField(
                value = pinInput,
                onValueChange = onPinChange,
                label = { Text("Safety PIN (4–6 digits)") },
                singleLine = true,
                enabled = !isSubmitting,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.fillMaxWidth(),
            )

            if (!pinErrorMessage.isNullOrBlank()) {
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
                            text = pinErrorMessage,
                            color = SafeMeshColors.ErrorText,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (!rateLimitedUntil.isNullOrBlank()) {
                            Text(
                                text = "Lockout expires: $rateLimitedUntil",
                                color = SafeMeshColors.ErrorText,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    enabled = !isSubmitting,
                    shape = SafeMeshShapes.ButtonShape,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Close", color = SafeMeshColors.TextPrimary)
                }

                Button(
                    onClick = onSubmit,
                    enabled = !isSubmitting && pinInput.length in 4..6,
                    shape = SafeMeshShapes.ButtonShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SafeMeshColors.EmergencyRed,
                        contentColor = SafeMeshColors.White,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    if (isSubmitting) {
                        CircularProgressIndicator(
                            color = SafeMeshColors.White,
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Text("Verify & Cancel")
                    }
                }
            }
        }
    }
}

@Composable
private fun SafeTimerOutcomeCard(
    latestTimer: SafeTimer,
    activeIncident: SosIncident?,
    conflict: SafeTimerIncidentConflict?,
    onOpenActiveSos: () -> Unit,
) {
    val hasConflictWithoutNewIncident =
        (conflict != null && conflict.hasConflict) ||
            (latestTimer.incidentId == null && latestTimer.conflictIncidentId != null)
    val linkedActiveIncident = activeIncident?.takeIf {
        it.status == "active" &&
            (it.id == latestTimer.incidentId || it.id == conflict?.conflictingIncidentId || it.id == latestTimer.conflictIncidentId)
    }

    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(
            containerColor = if (hasConflictWithoutNewIncident) {
                SafeMeshColors.WarningSurface
            } else {
                SafeMeshColors.ErrorSurface
            },
        ),
        border = BorderStroke(
            1.dp,
            if (hasConflictWithoutNewIncident) SafeMeshColors.WarningText else SafeMeshColors.EmergencyRed,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
        ) {
            if (hasConflictWithoutNewIncident) {
                val isStillActive = conflict?.activeIncidentConflict == true || linkedActiveIncident != null
                Text(
                    text = if (isStillActive) {
                        "Safe Timer Linked to Existing Active SOS"
                    } else {
                        "Safe Timer Closed (Earlier SOS Conflict)"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = SafeMeshColors.WarningText,
                )
                Text(
                    text = if (isStillActive) {
                        "An earlier emergency alert is already active, so no duplicate SOS was created."
                    } else {
                        "This timer expired while an earlier emergency alert was active, so no new SOS was created."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.WarningText,
                )
                if (linkedActiveIncident != null) {
                    Button(
                        onClick = onOpenActiveSos,
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.EmergencyRed,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Open Active SOS")
                    }
                }
            } else {
                Text(
                    text = "Safe Timer Triggered SOS",
                    style = MaterialTheme.typography.titleMedium,
                    color = SafeMeshColors.EmergencyRed,
                )
                Text(
                    text = "Your Safe Timer expired without PIN cancellation and escalated to an emergency alert.",
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.ErrorText,
                )
                if (linkedActiveIncident != null) {
                    Button(
                        onClick = onOpenActiveSos,
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.EmergencyRed,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("View Active SOS")
                    }
                }
            }
        }
    }
}

private fun formatRemainingDuration(remainingMs: Long): String {
    val totalSeconds = (remainingMs.coerceAtLeast(0L) + 999L) / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format("%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format("%02d:%02d", minutes, seconds)
    }
}
