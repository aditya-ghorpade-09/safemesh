package com.safemesh.app.ui.screens

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.safemesh.app.R
import com.safemesh.app.data.SafeTimer
import com.safemesh.app.data.SafeTimerStatus
import com.safemesh.app.data.SosHoldActivationRules
import com.safemesh.app.data.SosIncident
import com.safemesh.app.ui.components.SafeMeshDisplayFormatters
import com.safemesh.app.ui.components.SafeMeshStaggeredSection
import com.safemesh.app.ui.components.SafeMeshStatusPill
import com.safemesh.app.ui.components.SafeMeshBrandLogo
import com.safemesh.app.ui.components.SafeMeshStatusTone
import com.safemesh.app.ui.components.pressScaleFeedback
import com.safemesh.app.ui.components.rememberReducedMotionEnabled
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

enum class SafeMeshFeature(
    val title: String,
    val subtitle: String,
    @param:DrawableRes val iconRes: Int,
) {
    SAFE_ROUTE(
        title = "Safe Route",
        subtitle = "Find a safer way",
        iconRes = R.drawable.ic_safe_route,
    ),
    NEARBY_GUARDIAN(
        title = "Nearby Guardian",
        subtitle = "People around you",
        iconRes = R.drawable.ic_nearby_guardian,
    ),
    SAFE_TIMER(
        title = "Safe Timer",
        subtitle = "Check-in countdown",
        iconRes = R.drawable.ic_safe_timer,
    ),
    SAFETY_TOOLKIT(
        title = "Safety Toolkit",
        subtitle = "Emergency tools",
        iconRes = R.drawable.ic_safety_toolkit,
    ),
}

@Composable
fun HomeScreen(
    activeIncident: SosIncident?,
    openSafeTimer: SafeTimer? = null,
    lastTappedIncidentId: String?,
    lastTappedTriggerSource: String?,
    onOpenFeature: (SafeMeshFeature) -> Unit,
    onOpenProfileSettings: () -> Unit,
    onSosHoldCompleted: () -> Unit,
    onOpenActiveSos: () -> Unit,
    onOpenSafeTimer: () -> Unit = {},
) {
    val scrollState = rememberScrollState()
    val hasActiveIncident = activeIncident != null && activeIncident.status == "active"

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SafeMeshColors.MainBackground),
        contentAlignment = Alignment.TopCenter,
    ) {
        val maxContentWidth = if (maxWidth > 600.dp) 560.dp else maxWidth
        val isCompactLayout = maxWidth < 360.dp
        val sosRingOuterSize = if (isCompactLayout) 222.dp else 256.dp
        val sosButtonSize = if (isCompactLayout) 146.dp else 164.dp

        Column(
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = SafeMeshSpacing.Xl, vertical = SafeMeshSpacing.Lg),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            HomeHeader(
                isCompact = isCompactLayout,
                onOpenProfileSettings = onOpenProfileSettings,
            )

            AnimatedVisibility(
                visible = hasActiveIncident,
                enter = fadeIn(tween(220)),
                exit = fadeOut(tween(180)),
            ) {
                if (activeIncident != null && hasActiveIncident) {
                    Column {
                        Spacer(modifier = Modifier.height(SafeMeshSpacing.Lg))
                        ActiveSosBanner(
                            incident = activeIncident,
                            onOpenActiveSos = onOpenActiveSos,
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = openSafeTimer != null && openSafeTimer.status.isOpen,
                enter = fadeIn(tween(220)),
                exit = fadeOut(tween(180)),
            ) {
                if (openSafeTimer != null && openSafeTimer.status.isOpen) {
                    Column {
                        Spacer(modifier = Modifier.height(SafeMeshSpacing.Md))
                        ActiveSafeTimerBanner(
                            timer = openSafeTimer,
                            onOpenSafeTimer = onOpenSafeTimer,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Xl))

            SafeMeshStaggeredSection(index = 0) {
                FeatureGrid(
                    onOpenFeature = onOpenFeature,
                )
            }

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Section))

            SafeMeshStaggeredSection(index = 1) {
                SosHoldButton(
                    outerSize = sosRingOuterSize,
                    buttonSize = sosButtonSize,
                    hasActiveIncident = hasActiveIncident,
                    onHoldCompleted = onSosHoldCompleted,
                    onOpenActiveSos = onOpenActiveSos,
                )
            }

            if (lastTappedIncidentId != null) {
                Spacer(modifier = Modifier.height(SafeMeshSpacing.Lg))
                Card(
                    shape = SafeMeshShapes.CardShape,
                    colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                    border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(SafeMeshSpacing.Lg),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Recent SOS Alert Opened",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            SafeMeshStatusPill(label = "Alert", tone = SafeMeshStatusTone.DANGER)
                        }
                        Text(
                            text = "Triggered by ${SafeMeshDisplayFormatters.formatTriggerSource(lastTappedTriggerSource)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.TextSecondary,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(SafeMeshSpacing.Lg))
        }
    }
}

@Composable
private fun ActiveSosBanner(
    incident: SosIncident,
    onOpenActiveSos: () -> Unit,
) {
    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(containerColor = SafeMeshColors.ErrorSurface),
        border = BorderStroke(1.5.dp, SafeMeshColors.EmergencyRed),
        modifier = Modifier
            .fillMaxWidth()
            .clip(SafeMeshShapes.CardShape)
            .clickable(onClick = onOpenActiveSos),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(SafeMeshSpacing.Lg),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = SafeMeshSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SafeMeshStatusPill(
                    label = "SOS Active",
                    tone = SafeMeshStatusTone.DANGER,
                    livePulse = true,
                )
                Text(
                    text = SafeMeshDisplayFormatters.formatSosLocationSummary(incident.locationStatus),
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextPrimary,
                )
            }

            Button(
                onClick = onOpenActiveSos,
                shape = SafeMeshShapes.ButtonShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SafeMeshColors.EmergencyRed,
                    contentColor = SafeMeshColors.White,
                ),
            ) {
                Text("View SOS")
            }
        }
    }
}

@Composable
private fun ActiveSafeTimerBanner(
    timer: SafeTimer,
    onOpenSafeTimer: () -> Unit,
) {
    val isPending = timer.status == SafeTimerStatus.EXPIRY_PENDING
    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(
            containerColor = if (isPending) SafeMeshColors.ErrorSurface else SafeMeshColors.PrimaryBlueSoft,
        ),
        border = BorderStroke(
            1.dp,
            if (isPending) SafeMeshColors.EmergencyRed else SafeMeshColors.PrimaryBlue,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(SafeMeshShapes.CardShape)
            .clickable(onClick = onOpenSafeTimer),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(SafeMeshSpacing.Lg),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = SafeMeshSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SafeMeshStatusPill(
                    label = if (isPending) "PIN Window Active" else "Safe Timer Active",
                    tone = if (isPending) SafeMeshStatusTone.DANGER else SafeMeshStatusTone.INFO,
                    livePulse = true,
                )
                Text(
                    text = if (isPending) {
                        "Enter Safety PIN to cancel before deadline"
                    } else {
                        "Tap to view countdown, extend, or stop"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextPrimary,
                )
            }

            Button(
                onClick = onOpenSafeTimer,
                shape = SafeMeshShapes.ButtonShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isPending) SafeMeshColors.EmergencyRed else SafeMeshColors.PrimaryBlue,
                    contentColor = SafeMeshColors.White,
                ),
            ) {
                Text("Open")
            }
        }
    }
}

@Composable
private fun HomeHeader(
    isCompact: Boolean,
    onOpenProfileSettings: () -> Unit,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val settingsInteraction = remember { MutableInteractionSource() }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
            modifier = Modifier.weight(1f),
        ) {
            SafeMeshBrandLogo(
                size = if (isCompact) 40.dp else 46.dp,
                useFullVariant = false,
            )

            Column {
                Text(
                    text = "SafeMesh",
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Personal Safety Network",
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Card(
            shape = CircleShape,
            colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
            border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            modifier = Modifier
                .size(48.dp)
                .pressScaleFeedback(settingsInteraction, reducedMotion)
                .clip(CircleShape)
                .clickable(
                    interactionSource = settingsInteraction,
                    indication = null,
                    onClick = onOpenProfileSettings,
                ),
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_person_settings),
                    contentDescription = "Settings and profile",
                    tint = SafeMeshColors.TextPrimary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun FeatureGrid(
    onOpenFeature: (SafeMeshFeature) -> Unit,
) {
    val features = SafeMeshFeature.entries
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
    ) {
        for (rowStart in features.indices step 2) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
            ) {
                FeatureCard(
                    feature = features[rowStart],
                    onClick = { onOpenFeature(features[rowStart]) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                if (rowStart + 1 < features.size) {
                    FeatureCard(
                        feature = features[rowStart + 1],
                        onClick = { onOpenFeature(features[rowStart + 1]) },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                } else {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun FeatureCard(
    feature: SafeMeshFeature,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val interactionSource = remember { MutableInteractionSource() }

    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
        border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        modifier = modifier
            .pressScaleFeedback(interactionSource, reducedMotion)
            .clip(SafeMeshShapes.CardShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(SafeMeshSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(SafeMeshShapes.IconBadgeShape)
                    .background(SafeMeshColors.PrimaryBlueSoft),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(feature.iconRes),
                    contentDescription = feature.title,
                    tint = SafeMeshColors.PrimaryBlue,
                    modifier = Modifier.size(24.dp),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = feature.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = feature.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SosHoldButton(
    outerSize: Dp,
    buttonSize: Dp,
    hasActiveIncident: Boolean,
    enabled: Boolean = true,
    onHoldCompleted: () -> Unit,
    onOpenActiveSos: () -> Unit,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val holdProgress = remember { Animatable(0f) }
    var isHolding by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val ringBaseRatio = (buttonSize.value / outerSize.value).coerceIn(0.45f, 0.85f)
    val arcRingSize = buttonSize + ((outerSize - buttonSize) * 0.48f)

    // Continuous concentric expanding rings + gentle breathing pulse when idle/active
    val infiniteTransition = rememberInfiniteTransition(label = "sosRings")
    val ring1Phase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ring1",
    )
    val ring2Phase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, delayMillis = 730, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ring2",
    )
    val ring3Phase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, delayMillis = 1460, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ring3",
    )
    val idleBreath by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.035f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "sosBreath",
    )

    val buttonScale by animateFloatAsState(
        targetValue = when {
            !enabled -> 0.98f
            isHolding -> 0.94f
            reducedMotion -> 1f
            else -> idleBreath
        },
        animationSpec = spring(stiffness = 500f, dampingRatio = 0.7f),
        label = "sosButtonScale",
    )

    val coreColor = when {
        !enabled -> SafeMeshColors.TextMuted
        isHolding -> SafeMeshColors.EmergencyRedPressed
        else -> SafeMeshColors.EmergencyRed
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
    ) {
        Box(
            modifier = Modifier.size(outerSize),
            contentAlignment = Alignment.Center,
        ) {
            if (enabled && !reducedMotion) {
                listOf(ring1Phase, ring2Phase, ring3Phase).forEach { phase ->
                    val ringScale = ringBaseRatio + (1f - ringBaseRatio) * phase
                    val ringAlpha = (1f - phase) * if (hasActiveIncident) 0.42f else 0.30f
                    Box(
                        modifier = Modifier
                            .size(outerSize)
                            .scale(ringScale)
                            .alpha(ringAlpha)
                            .clip(CircleShape)
                            .background(SafeMeshColors.EmergencyRed),
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(outerSize)
                        .clip(CircleShape)
                        .background(SafeMeshColors.EmergencyRedRingOuter),
                )
                Box(
                    modifier = Modifier
                        .size(arcRingSize)
                        .clip(CircleShape)
                        .background(SafeMeshColors.EmergencyRedRingMiddle),
                )
            }

            // Hold-progress indicator arc
            Canvas(modifier = Modifier.size(arcRingSize)) {
                if (holdProgress.value > 0f) {
                    drawArc(
                        color = SafeMeshColors.EmergencyRed,
                        startAngle = -90f,
                        sweepAngle = 360f * holdProgress.value,
                        useCenter = false,
                        style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }

            // Main Circular SOS Centerpiece
            Box(
                modifier = Modifier
                    .size(buttonSize)
                    .scale(buttonScale)
                    .shadow(elevation = if (isHolding) 6.dp else 12.dp, shape = CircleShape, clip = false)
                    .clip(CircleShape)
                    .background(coreColor)
                    .then(
                        when {
                            !enabled -> Modifier
                            hasActiveIncident -> Modifier.clickable(onClick = onOpenActiveSos)
                            else -> Modifier.pointerInput(Unit) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    isHolding = true
                                    var completedHold = false
                                    val holdAnimJob = scope.launch {
                                        try {
                                            holdProgress.snapTo(0f)
                                            holdProgress.animateTo(
                                                targetValue = 1f,
                                                animationSpec = tween(
                                                    durationMillis = SosHoldActivationRules.REQUIRED_HOLD_DURATION_MS.toInt(),
                                                    easing = LinearEasing,
                                                ),
                                            )
                                            completedHold = true
                                            isHolding = false
                                            onHoldCompleted()
                                        } catch (_: CancellationException) {
                                            // Released early before 1.5s; cancel smoothly
                                        }
                                    }

                                    waitForUpOrCancellation()
                                    if (!completedHold) {
                                        isHolding = false
                                        holdAnimJob.cancel()
                                        scope.launch {
                                            holdProgress.animateTo(0f, animationSpec = tween(180))
                                        }
                                    }
                                }
                            }
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Xs),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_emergency_phone),
                        contentDescription = "SOS emergency button",
                        tint = SafeMeshColors.White,
                        modifier = Modifier.size(36.dp),
                    )
                    Text(
                        text = "SOS",
                        color = SafeMeshColors.White,
                        fontSize = 27.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.6.sp,
                    )
                }
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = when {
                    !enabled -> "SOS UNAVAILABLE"
                    hasActiveIncident -> "SOS ACTIVE — TAP TO VIEW"
                    isHolding -> "HOLDING..."
                    else -> "HOLD FOR SOS"
                },
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = if (hasActiveIncident || isHolding) {
                    SafeMeshColors.EmergencyRed
                } else {
                    SafeMeshColors.TextSecondary
                },
                letterSpacing = 1.2.sp,
                textAlign = TextAlign.Center,
            )
            if (enabled && !hasActiveIncident && !isHolding) {
                Text(
                    text = "Press and hold 1.5s to alert Guardians & contacts",
                    style = MaterialTheme.typography.bodySmall,
                    color = SafeMeshColors.TextSecondary,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
