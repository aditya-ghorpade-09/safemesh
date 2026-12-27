package com.safemesh.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object SafeMeshColors {
    val EmergencyRed = Color(0xFFF00016)
    val EmergencyRedPressed = Color(0xFFD10014)
    val EmergencyRedRingMiddle = Color(0x2EF00016)
    val EmergencyRedRingOuter = Color(0x14F00016)
    val EmergencyRedSoft = Color(0x14F00016)

    val MainBackground = Color(0xFFF4F7FA)
    val SubtleSurface = Color(0xFFF8FAFC)
    val CardSurface = Color(0xFFFFFFFF)
    val CardBorder = Color(0xFFE2E8F0)

    val PrimaryBlue = Color(0xFF2584E8)
    val PrimaryBlueSoft = Color(0x162584E8)
    val SafeGreen = Color(0xFF00B887)
    val SafeGreenSoft = Color(0x1A00B887)

    val TextPrimary = Color(0xFF172033)
    val TextSecondary = Color(0xFF64748B)
    val TextMuted = Color(0xFF94A3B8)
    val White = Color(0xFFFFFFFF)

    val ErrorSurface = Color(0xFFFFEBEE)
    val ErrorText = Color(0xFFB71C1C)
    val WarningSurface = Color(0xFFFFF8E1)
    val WarningText = Color(0xFF7C4D00)
}

object SafeMeshSpacing {
    val Xs = 4.dp
    val Sm = 8.dp
    val Md = 12.dp
    val Lg = 16.dp
    val Xl = 20.dp
    val Xxl = 24.dp
    val Section = 28.dp
}

object SafeMeshShapes {
    val CardShape = RoundedCornerShape(20.dp)
    val SubCardShape = RoundedCornerShape(14.dp)
    val ButtonShape = RoundedCornerShape(14.dp)
    val IconBadgeShape = RoundedCornerShape(14.dp)
    val PillShape = RoundedCornerShape(999.dp)
}

val SafeMeshTypography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.3).sp,
        color = SafeMeshColors.TextPrimary,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 21.sp,
        lineHeight = 27.sp,
        letterSpacing = (-0.2).sp,
        color = SafeMeshColors.TextPrimary,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        color = SafeMeshColors.TextPrimary,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        color = SafeMeshColors.TextPrimary,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = SafeMeshColors.TextPrimary,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = SafeMeshColors.TextPrimary,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 18.sp,
        color = SafeMeshColors.TextSecondary,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.2.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.1.sp,
    ),
)

private val SafeMeshLightColorScheme = lightColorScheme(
    primary = SafeMeshColors.PrimaryBlue,
    onPrimary = SafeMeshColors.White,
    secondary = SafeMeshColors.SafeGreen,
    onSecondary = SafeMeshColors.White,
    error = SafeMeshColors.EmergencyRed,
    onError = SafeMeshColors.White,
    background = SafeMeshColors.MainBackground,
    onBackground = SafeMeshColors.TextPrimary,
    surface = SafeMeshColors.CardSurface,
    onSurface = SafeMeshColors.TextPrimary,
    surfaceVariant = SafeMeshColors.SubtleSurface,
    onSurfaceVariant = SafeMeshColors.TextSecondary,
    outline = SafeMeshColors.CardBorder,
)

private val SafeMeshMaterialShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = SafeMeshShapes.ButtonShape,
    large = SafeMeshShapes.CardShape,
)

@Composable
fun SafeMeshTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SafeMeshLightColorScheme,
        typography = SafeMeshTypography,
        shapes = SafeMeshMaterialShapes,
        content = content,
    )
}
