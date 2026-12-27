package com.safemesh.app.ui.components

import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.safemesh.app.R
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class SafeMeshStatusTone {
    NEUTRAL,
    INFO,
    SUCCESS,
    WARNING,
    DANGER,
}

/**
 * Pure JVM-testable relative timestamp & user-friendly label helpers.
 */
object SafeMeshDisplayFormatters {
    private val DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.US)

    fun formatRelativeTime(
        isoTimestamp: String?,
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val raw = isoTimestamp?.trim().orEmpty()
        if (raw.isEmpty()) return "Not yet"
        val parsedMs = runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull() ?: return "Recently"
        val diffMs = (nowEpochMs - parsedMs).coerceAtLeast(0L)
        val diffSec = diffMs / 1_000L
        return when {
            diffSec < 45L -> "Just now"
            diffSec < 3_600L -> {
                val mins = (diffSec / 60L).coerceAtLeast(1L)
                if (mins == 1L) "1 minute ago" else "$mins minutes ago"
            }
            diffSec < 86_400L -> {
                val hrs = (diffSec / 3_600L).coerceAtLeast(1L)
                if (hrs == 1L) "1 hour ago" else "$hrs hours ago"
            }
            else -> runCatching {
                Instant.ofEpochMilli(parsedMs).atZone(zoneId).format(DATE_TIME_FORMATTER)
            }.getOrDefault("Earlier")
        }
    }

    fun formatTriggerSource(triggerSource: String?): String = when (triggerSource?.trim()?.lowercase(Locale.US)) {
        "manual_sos" -> "Manual SOS Button"
        "motion_detection" -> "Phone-Snatch Motion Alert"
        "safe_timer" -> "Safe Timer Expiry"
        else -> "Emergency SOS"
    }

    fun formatSosLocationSummary(locationStatus: String?): String = when (locationStatus?.trim()?.lowercase(Locale.US)) {
        "live_gps" -> "Live GPS location active"
        "last_known" -> "Using last known device location"
        "unavailable" -> "Location unavailable at trigger"
        else -> "Checking location status"
    }
}

@Composable
fun rememberReducedMotionEnabled(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1.0f,
            ) == 0f
        }.getOrDefault(false)
    }
}

fun Modifier.pressScaleFeedback(
    interactionSource: MutableInteractionSource,
    reducedMotion: Boolean,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (!reducedMotion && pressed) 0.975f else 1f,
        animationSpec = spring(stiffness = 700f, dampingRatio = 0.75f),
        label = "pressScale",
    )
    this.scale(scale)
}

@Composable
fun SafeMeshStaggeredSection(
    index: Int,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    var visible by remember { mutableStateOf(reducedMotion) }

    LaunchedEffect(reducedMotion) {
        if (!visible) {
            visible = true
        }
    }

    if (reducedMotion) {
        Box(modifier = modifier) { content() }
    } else {
        val delayMs = (index * 35).coerceAtMost(140)
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(animationSpec = tween(220, delayMillis = delayMs)) +
                slideInVertically(
                    animationSpec = tween(240, delayMillis = delayMs, easing = FastOutSlowInEasing),
                    initialOffsetY = { it / 10 },
                ),
            modifier = modifier,
        ) {
            content()
        }
    }
}

@Composable
fun SafeMeshBrandLogo(
    size: Dp,
    useFullVariant: Boolean = size >= 72.dp,
    modifier: Modifier = Modifier,
) {
    val drawableRes = if (useFullVariant) {
        R.drawable.ic_safemesh_logo_full
    } else {
        R.drawable.ic_safemesh_brand_badge
    }
    Image(
        painter = painterResource(drawableRes),
        contentDescription = "SafeMesh logo",
        contentScale = ContentScale.Fit,
        modifier = modifier.size(size),
    )
}

@Composable
fun SafeMeshTopBar(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val backInteraction = remember { MutableInteractionSource() }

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
            Card(
                shape = CircleShape,
                colors = CardDefaults.cardColors(containerColor = SafeMeshColors.CardSurface),
                border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                modifier = Modifier
                    .size(48.dp)
                    .pressScaleFeedback(backInteraction, reducedMotion)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = backInteraction,
                        indication = null,
                        onClick = onBack,
                    ),
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_arrow_back),
                        contentDescription = "Navigate back",
                        tint = SafeMeshColors.TextPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (trailing != null) {
            trailing()
        }
    }
}

@Composable
fun SafeMeshCard(
    modifier: Modifier = Modifier,
    containerColor: Color = SafeMeshColors.CardSurface,
    borderColor: Color = SafeMeshColors.CardBorder,
    borderWidth: Dp = 1.dp,
    elevation: Dp = 2.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        shape = SafeMeshShapes.CardShape,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(borderWidth, borderColor),
        elevation = CardDefaults.cardElevation(defaultElevation = elevation),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Xl),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
            content = content,
        )
    }
}

@Composable
fun SafeMeshStatusPill(
    label: String,
    tone: SafeMeshStatusTone,
    livePulse: Boolean = false,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val (bg, fg) = when (tone) {
        SafeMeshStatusTone.SUCCESS -> SafeMeshColors.SafeGreenSoft to SafeMeshColors.SafeGreen
        SafeMeshStatusTone.INFO -> SafeMeshColors.PrimaryBlueSoft to SafeMeshColors.PrimaryBlue
        SafeMeshStatusTone.WARNING -> SafeMeshColors.WarningSurface to SafeMeshColors.WarningText
        SafeMeshStatusTone.DANGER -> SafeMeshColors.ErrorSurface to SafeMeshColors.EmergencyRed
        SafeMeshStatusTone.NEUTRAL -> SafeMeshColors.MainBackground to SafeMeshColors.TextSecondary
    }

    val dotAlpha = if (livePulse && !reducedMotion) {
        val transition = rememberInfiniteTransition(label = "liveDot")
        val alpha by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.25f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "dotAlpha",
        )
        alpha
    } else {
        1f
    }

    Surface(
        shape = SafeMeshShapes.PillShape,
        color = bg,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            if (livePulse) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .alpha(dotAlpha)
                        .clip(CircleShape)
                        .background(fg),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun SafeMeshFeedbackBanner(
    message: String?,
    tone: SafeMeshStatusTone,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val (bg, fg, border) = when (tone) {
        SafeMeshStatusTone.SUCCESS -> Triple(
            SafeMeshColors.SafeGreenSoft,
            SafeMeshColors.SafeGreen,
            SafeMeshColors.SafeGreen.copy(alpha = 0.35f),
        )
        SafeMeshStatusTone.WARNING -> Triple(
            SafeMeshColors.WarningSurface,
            SafeMeshColors.WarningText,
            SafeMeshColors.WarningText.copy(alpha = 0.35f),
        )
        SafeMeshStatusTone.DANGER -> Triple(
            SafeMeshColors.ErrorSurface,
            SafeMeshColors.ErrorText,
            SafeMeshColors.EmergencyRed.copy(alpha = 0.45f),
        )
        SafeMeshStatusTone.INFO, SafeMeshStatusTone.NEUTRAL -> Triple(
            SafeMeshColors.PrimaryBlueSoft,
            SafeMeshColors.PrimaryBlue,
            SafeMeshColors.PrimaryBlue.copy(alpha = 0.35f),
        )
    }

    AnimatedVisibility(
        visible = !message.isNullOrBlank(),
        enter = if (reducedMotion) fadeIn(tween(1)) else fadeIn(tween(200)) + expandVertically(),
        exit = if (reducedMotion) fadeOut(tween(1)) else fadeOut(tween(160)) + shrinkVertically(),
    ) {
        if (!message.isNullOrBlank()) {
            Surface(
                shape = SafeMeshShapes.SubCardShape,
                color = bg,
                border = BorderStroke(1.dp, border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = SafeMeshSpacing.Lg, vertical = SafeMeshSpacing.Md),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = fg,
                        modifier = Modifier.weight(1f),
                    )
                    if (!actionLabel.isNullOrBlank() && onAction != null) {
                        TextButton(onClick = onAction) {
                            Text(actionLabel, color = fg, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SafeMeshIconRow(
    @DrawableRes iconRes: Int,
    iconTint: Color,
    iconBg: Color,
    title: String,
    subtitle: String,
    statusPill: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(SafeMeshShapes.IconBadgeShape)
                .background(iconBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = title,
                tint = iconTint,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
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
        if (statusPill != null) {
            statusPill()
        }
    }
}

@Composable
fun SafeMeshSkeletonCard(
    lines: Int = 2,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val alpha = if (reducedMotion) {
        0.55f
    } else {
        val transition = rememberInfiniteTransition(label = "skeleton")
        val a by transition.animateFloat(
            initialValue = 0.4f,
            targetValue = 0.85f,
            animationSpec = infiniteRepeatable(
                animation = tween(850, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "skeletonAlpha",
        )
        a
    }

    Surface(
        shape = SafeMeshShapes.SubCardShape,
        color = SafeMeshColors.SubtleSurface,
        border = BorderStroke(1.dp, SafeMeshColors.CardBorder),
        modifier = modifier
            .fillMaxWidth()
            .semantics { },
    ) {
        Column(
            modifier = Modifier.padding(SafeMeshSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
        ) {
            repeat(lines.coerceIn(1, 4)) { idx ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth(if (idx == 0) 0.55f else 0.85f)
                        .height(12.dp)
                        .alpha(alpha)
                        .clip(SafeMeshShapes.PillShape)
                        .background(SafeMeshColors.CardBorder),
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
        }
    }
}
