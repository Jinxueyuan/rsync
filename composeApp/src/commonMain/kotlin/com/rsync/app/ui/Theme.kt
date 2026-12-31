package com.rsync.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Semantic color tokens. Screens and shared components read these instead of raw hex values so
 * light and dark stay in parity and a palette change touches a single place.
 */
@Immutable
data class AppColors(
    val background: Color,
    val backgroundAlt: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val surfaceSunken: Color,
    val border: Color,
    val borderStrong: Color,
    val accent: Color,
    val onAccent: Color,
    val accentSoft: Color,
    val textMain: Color,
    val textDim: Color,
    val textFaint: Color,
    val warn: Color,
    val warnSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val info: Color,
    val infoSoft: Color,
    val success: Color,
    val successSoft: Color,
    val scrim: Color
)

private val DarkColors = AppColors(
    background = Color(0xFF0A1118),
    backgroundAlt = Color(0xFF0E1821),
    surface = Color(0xFF131E29),
    surfaceAlt = Color(0xFF1A2836),
    surfaceSunken = Color(0xFF0C151D),
    border = Color(0x1FFFFFFF),
    borderStrong = Color(0x38FFFFFF),
    accent = Color(0xFF4DD0A8),
    onAccent = Color(0xFF04201A),
    accentSoft = Color(0xFF1D4A40),
    textMain = Color(0xFFEAF2F8),
    textDim = Color(0xFF9DB2C4),
    // AA (>=4.5:1) on background/surface/surfaceAlt/surfaceSunken.
    textFaint = Color(0xFF8199AD),
    warn = Color(0xFFF2C94C),
    warnSoft = Color(0xFF3A3018),
    danger = Color(0xFFFF7B7B),
    dangerSoft = Color(0xFF3A1E22),
    info = Color(0xFF8AB4F8),
    infoSoft = Color(0xFF1B2C44),
    success = Color(0xFF4DD0A8),
    successSoft = Color(0xFF16382F),
    scrim = Color(0x99000000)
)

private val LightColors = AppColors(
    background = Color(0xFFF4F7FA),
    backgroundAlt = Color(0xFFEBF0F5),
    surface = Color(0xFFFFFFFF),
    surfaceAlt = Color(0xFFF1F5F9),
    surfaceSunken = Color(0xFFE7EDF3),
    border = Color(0x14000000),
    borderStrong = Color(0x2E000000),
    accent = Color(0xFF0E8C6C),
    onAccent = Color(0xFFFFFFFF),
    accentSoft = Color(0xFFD3F1E7),
    textMain = Color(0xFF10202B),
    textDim = Color(0xFF51636F),
    // AA (>=4.5:1) on background/surface/surfaceAlt/surfaceSunken.
    textFaint = Color(0xFF5A6D7B),
    warn = Color(0xFF9A6B00),
    warnSoft = Color(0xFFFFF1CC),
    danger = Color(0xFFC53434),
    dangerSoft = Color(0xFFFDE4E4),
    info = Color(0xFF2B6BD6),
    infoSoft = Color(0xFFE1ECFD),
    success = Color(0xFF0E8C6C),
    successSoft = Color(0xFFD3F1E7),
    scrim = Color(0x66000000)
)

/** 4/8dp rhythm spacing scale used across screens. */
@Immutable
data class AppSpacing(
    val xxs: Dp = 2.dp,
    val xs: Dp = 4.dp,
    val sm: Dp = 8.dp,
    val md: Dp = 12.dp,
    val lg: Dp = 16.dp,
    val xl: Dp = 24.dp,
    val xxl: Dp = 32.dp
)

/** Shared motion tokens: short, purposeful transitions. */
@Immutable
data class AppMotion(
    val fast: Int = 150,
    val normal: Int = 220,
    val slow: Int = 320
)

object AppTheme {
    val spacing = AppSpacing()
    val motion = AppMotion()

    val colors: AppColors
        @Composable @ReadOnlyComposable get() = LocalAppColors.current

    val shapes = Shapes(
        extraSmall = RoundedCornerShape(6.dp),
        small = RoundedCornerShape(10.dp),
        medium = RoundedCornerShape(14.dp),
        large = RoundedCornerShape(18.dp),
        extraLarge = RoundedCornerShape(26.dp)
    )

    val typography = Typography(
        displaySmall = TextStyle(fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
        headlineMedium = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
        headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
        titleLarge = TextStyle(fontSize = 19.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
        titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
        bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
        bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
        bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
        labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
        labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
        labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium)
    )
}

val LocalAppColors = staticCompositionLocalOf { DarkColors }

/**
 * Applies the app palette, typography and shapes, following the system dark-mode setting so both
 * themes stay readable without a manual toggle.
 */
@Composable
fun RsyncTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colors = if (darkTheme) DarkColors else LightColors
    val scheme = if (darkTheme) {
        darkColorScheme(
            primary = colors.accent,
            onPrimary = colors.onAccent,
            primaryContainer = colors.accentSoft,
            onPrimaryContainer = colors.accent,
            secondary = colors.info,
            onSecondary = colors.onAccent,
            background = colors.background,
            onBackground = colors.textMain,
            surface = colors.surface,
            onSurface = colors.textMain,
            surfaceVariant = colors.surfaceAlt,
            onSurfaceVariant = colors.textDim,
            outline = colors.borderStrong,
            outlineVariant = colors.border,
            error = colors.danger,
            onError = colors.onAccent,
            errorContainer = colors.dangerSoft,
            onErrorContainer = colors.danger
        )
    } else {
        lightColorScheme(
            primary = colors.accent,
            onPrimary = colors.onAccent,
            primaryContainer = colors.accentSoft,
            onPrimaryContainer = colors.accent,
            secondary = colors.info,
            onSecondary = colors.onAccent,
            background = colors.background,
            onBackground = colors.textMain,
            surface = colors.surface,
            onSurface = colors.textMain,
            surfaceVariant = colors.surfaceAlt,
            onSurfaceVariant = colors.textDim,
            outline = colors.borderStrong,
            outlineVariant = colors.border,
            error = colors.danger,
            onError = colors.onAccent,
            errorContainer = colors.dangerSoft,
            onErrorContainer = colors.danger
        )
    }
    CompositionLocalProvider(LocalAppColors provides colors) {
        MaterialTheme(
            colorScheme = scheme,
            typography = AppTheme.typography,
            shapes = AppTheme.shapes,
            content = content
        )
    }
}
