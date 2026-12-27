package com.safemesh.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.safemesh.app.R
import com.safemesh.app.data.SafetyPinStatus
import com.safemesh.app.ui.components.SafeMeshCard
import com.safemesh.app.ui.components.SafeMeshFeedbackBanner
import com.safemesh.app.ui.components.SafeMeshSkeletonCard
import com.safemesh.app.ui.components.SafeMeshStaggeredSection
import com.safemesh.app.ui.components.SafeMeshStatusPill
import com.safemesh.app.ui.components.SafeMeshStatusTone
import com.safemesh.app.ui.components.SafeMeshTopBar
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing

@Composable
fun SafetyPinScreen(
    pinStatus: SafetyPinStatus?,
    statusError: String?,
    isLoadingStatus: Boolean,
    isSubmitting: Boolean,
    submitError: String?,
    submitSuccessMessage: String?,
    onBack: () -> Unit,
    onRefreshStatus: () -> Unit,
    onSubmitPin: (hasExistingPin: Boolean, currentPin: String, newPin: String, confirmNewPin: String) -> Unit,
) {
    var currentPin by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var confirmPin by remember { mutableStateOf("") }

    // Ensure transient PIN fields are wiped from memory whenever leaving the screen
    DisposableEffect(Unit) {
        onDispose {
            currentPin = ""
            newPin = ""
            confirmPin = ""
        }
    }

    val hasExistingPin = pinStatus?.hasSafetyPin == true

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
                title = "Safety PIN",
                subtitle = "Server-verified emergency PIN",
                onBack = onBack,
            )

            when {
                isLoadingStatus && pinStatus == null -> {
                    SafeMeshStaggeredSection(index = 0) {
                        SafeMeshSkeletonCard(lines = 3)
                    }
                }

                statusError != null && pinStatus == null -> {
                    SafeMeshStaggeredSection(index = 0) {
                        SafeMeshFeedbackBanner(
                            message = statusError,
                            tone = SafeMeshStatusTone.DANGER,
                            actionLabel = "Retry",
                            onAction = onRefreshStatus,
                        )
                    }
                }

                else -> {
                    SafeMeshStaggeredSection(index = 0) {
                        SafeMeshCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_shield_logo),
                                        contentDescription = null,
                                        tint = if (hasExistingPin) SafeMeshColors.SafeGreen else SafeMeshColors.PrimaryBlue,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        text = if (hasExistingPin) "Change Safety PIN" else "Create Safety PIN",
                                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                    )
                                }
                                SafeMeshStatusPill(
                                    label = if (hasExistingPin) "Configured" else "Not Set",
                                    tone = if (hasExistingPin) SafeMeshStatusTone.SUCCESS else SafeMeshStatusTone.WARNING,
                                )
                            }

                            Text(
                                text = if (hasExistingPin) {
                                    "Enter your current Safety PIN for server verification, then enter and confirm your new 4–6 digit PIN."
                                } else {
                                    "Create a 4–6 digit Safety PIN. It is hashed and verified exclusively on the SafeMesh server and required to cancel active SOS alerts."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = SafeMeshColors.TextSecondary,
                            )

                            if (hasExistingPin) {
                                OutlinedTextField(
                                    value = currentPin,
                                    onValueChange = { next ->
                                        if (next.length <= 6 && next.all { it.isDigit() }) {
                                            currentPin = next
                                        }
                                    },
                                    label = { Text("Current Safety PIN") },
                                    singleLine = true,
                                    enabled = !isSubmitting,
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                    shape = SafeMeshShapes.ButtonShape,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }

                            OutlinedTextField(
                                value = newPin,
                                onValueChange = { next ->
                                    if (next.length <= 6 && next.all { it.isDigit() }) {
                                        newPin = next
                                    }
                                },
                                label = { Text("New Safety PIN (4–6 digits)") },
                                singleLine = true,
                                enabled = !isSubmitting,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                shape = SafeMeshShapes.ButtonShape,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            OutlinedTextField(
                                value = confirmPin,
                                onValueChange = { next ->
                                    if (next.length <= 6 && next.all { it.isDigit() }) {
                                        confirmPin = next
                                    }
                                },
                                label = { Text("Confirm New Safety PIN") },
                                singleLine = true,
                                enabled = !isSubmitting,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                shape = SafeMeshShapes.ButtonShape,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            SafeMeshFeedbackBanner(
                                message = submitError,
                                tone = SafeMeshStatusTone.DANGER,
                            )

                            SafeMeshFeedbackBanner(
                                message = submitSuccessMessage,
                                tone = SafeMeshStatusTone.SUCCESS,
                            )

                            Spacer(modifier = Modifier.height(SafeMeshSpacing.Xs))

                            Button(
                                onClick = {
                                    val c = currentPin
                                    val n = newPin
                                    val cf = confirmPin
                                    currentPin = ""
                                    newPin = ""
                                    confirmPin = ""
                                    onSubmitPin(hasExistingPin, c, n, cf)
                                },
                                enabled = !isSubmitting,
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
                                        text = if (hasExistingPin) "Update Safety PIN" else "Save Safety PIN",
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
