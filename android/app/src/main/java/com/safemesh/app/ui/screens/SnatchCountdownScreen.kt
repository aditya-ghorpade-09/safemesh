package com.safemesh.app.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.safemesh.app.ui.components.SafeMeshCard
import com.safemesh.app.ui.components.SafeMeshStaggeredSection
import com.safemesh.app.ui.components.SafeMeshStatusPill
import com.safemesh.app.ui.components.SafeMeshStatusTone
import com.safemesh.app.ui.components.rememberReducedMotionEnabled
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing

@Composable
fun SnatchCountdownScreen(
    secondsRemaining: Int,
    isDispatching: Boolean,
    onCancelWithoutPin: () -> Unit,
    onBackHome: () -> Unit,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val pulseScale = if (reducedMotion || isDispatching) {
        1f
    } else {
        val transition = rememberInfiniteTransition(label = "snatchCountdownPulse")
        val animated by transition.animateFloat(
            initialValue = 1f,
            targetValue = 1.07f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 700, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "snatchScale",
        )
        animated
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
            SafeMeshStatusPill(
                label = if (isDispatching) "Sending Alert" else "Motion Detection Triggered",
                tone = SafeMeshStatusTone.DANGER,
                livePulse = true,
            )

            Surface(
                shape = CircleShape,
                color = SafeMeshColors.EmergencyRedRingMiddle,
                modifier = Modifier
                    .size(132.dp)
                    .scale(pulseScale),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isDispatching) {
                        CircularProgressIndicator(
                            color = SafeMeshColors.EmergencyRed,
                            modifier = Modifier.size(44.dp),
                            strokeWidth = 4.dp,
                        )
                    } else {
                        Text(
                            text = "${secondsRemaining.coerceAtLeast(0)}",
                            fontSize = 48.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = SafeMeshColors.EmergencyRed,
                        )
                    }
                }
            }

            SafeMeshStaggeredSection(index = 0) {
                SafeMeshCard(
                    containerColor = SafeMeshColors.ErrorSurface,
                    borderColor = SafeMeshColors.EmergencyRed,
                    borderWidth = 1.5.dp,
                    elevation = 4.dp,
                ) {
                    Text(
                        text = if (isDispatching) {
                            "Activating Emergency SOS..."
                        } else {
                            "Suspected Phone Snatch Detected"
                        },
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = SafeMeshColors.EmergencyRed,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = if (isDispatching) {
                            "Sending your SOS alert, GPS location, emergency contacts, and Guardian notifications."
                        } else {
                            "SafeMesh detected a sudden jolt above 28.0 m/s². An emergency SOS will activate automatically when the countdown ends. No Safety PIN is required to cancel."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = SafeMeshColors.TextPrimary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Sm))

            if (!isDispatching) {
                Button(
                    onClick = onCancelWithoutPin,
                    shape = SafeMeshShapes.ButtonShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SafeMeshColors.SafeGreen,
                        contentColor = SafeMeshColors.White,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                ) {
                    Text(
                        text = "Cancel SOS (No PIN Required)",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            } else {
                OutlinedButton(
                    onClick = onBackHome,
                    shape = SafeMeshShapes.ButtonShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Return to Home", color = SafeMeshColors.TextPrimary)
                }
            }
        }
    }
}
