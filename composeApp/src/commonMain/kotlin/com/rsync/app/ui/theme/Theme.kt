package com.rsync.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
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

/** User-selectable appearance mode. */
enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

/** CompositionLocal payload exposing the active [ThemeMode] and its setter. */
@Immutable
data class ThemeModeState(
    val mode: ThemeMode,
    val onModeChange: (ThemeMode) -> Unit,
    val dynamicColor: Boolean = true,
    val onDynamicColorChange: (Boolean) -> Unit = {},
    val supportsDynamicColor: Boolean = false
)

val LocalThemeMode = staticCompositionLocalOf {
    ThemeModeState(mode = ThemeMode.SYSTEM, onModeChange = {})
}

/**
 * Semantic color facade backed by the active Material 3 [ColorScheme] plus
 * status tones (warn / info / success) that Material 3 does not define as
 * core roles. Because core tokens read directly from [ColorScheme], every
 * screen automatically adapts to Android 12+ dynamic color as well as the
 * default brand palette.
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

/**
 * Standard Material 3 brand palettes with full 5-level surface container
 * elevation roles (surfaceContainerLowest .. surfaceContainerHighest).
 */
private val BrandDarkColorScheme = darkColorScheme(
    primary = Color(0xFF4DD0A8),
    onPrimary = Color(0xFF003829),
    primaryContainer = Color(0xFF00513D),
    onPrimaryContainer = Color(0xFF9DF5D6),
    secondary = Color(0xFFB1CCC2),
    onSecondary = Color(0xFF1D352E),
    secondaryContainer = Color(0xFF334B44),
    onSecondaryContainer = Color(0xFFCDE8DE),
    tertiary = Color(0xFF8AB4F8),
    onTertiary = Color(0xFF002E69),
    tertiaryContainer = Color(0xFF1B2C44),
    onTertiaryContainer = Color(0xFFD3E3FD),
    background = Color(0xFF0B1218),
    onBackground = Color(0xFFE6EEF4),
    surface = Color(0xFF0B1218),
    onSurface = Color(0xFFE6EEF4),
    surfaceVariant = Color(0xFF1C2833),
    onSurfaceVariant = Color(0xFF9DB2C4),
    surfaceContainerLowest = Color(0xFF070D12),
    surfaceContainerLow = Color(0xFF121C26),
    surfaceContainer = Color(0xFF16212C),
    surfaceContainerHigh = Color(0xFF1D2A37),
    surfaceContainerHighest = Color(0xFF253443),
    outline = Color(0xFF536676),
    outlineVariant = Color(0xFF2A3B4A),
    error = Color(0xFFFF7B7B),
    onError = Color(0xFF5F0A14),
    errorContainer = Color(0xFF3A1E22),
    onErrorContainer = Color(0xFFFFDAD6),
    scrim = Color(0x99000000)
)

private val BrandLightColorScheme = lightColorScheme(
    primary = Color(0xFF0E8C6C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3F1E7),
    onPrimaryContainer = Color(0xFF002117),
    secondary = Color(0xFF4A635B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCDE8DE),
    onSecondaryContainer = Color(0xFF062019),
    tertiary = Color(0xFF2B6BD6),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE1ECFD),
    onTertiaryContainer = Color(0xFF001B3E),
    background = Color(0xFFF5F8FA),
    onBackground = Color(0xFF10202B),
    surface = Color(0xFFF5F8FA),
    onSurface = Color(0xFF10202B),
    surfaceVariant = Color(0xFFE4ECF2),
    onSurfaceVariant = Color(0xFF4B5E6B),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF0F4F8),
    surfaceContainerHigh = Color(0xFFE8EEF4),
    surfaceContainerHighest = Color(0xFFE0E8F0),
    outline = Color(0xFF728492),
    outlineVariant = Color(0xFFCED8E1),
    error = Color(0xFFC53434),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFDE4E4),
    onErrorContainer = Color(0xFF410002),
    scrim = Color(0x66000000)
)

private fun appColorsFrom(scheme: ColorScheme, darkTheme: Boolean): AppColors = AppColors(
    background = scheme.background,
    backgroundAlt = scheme.surfaceContainer,
    surface = scheme.surfaceContainerLow,
    surfaceAlt = scheme.surfaceContainerHigh,
    surfaceSunken = scheme.surfaceContainerLowest,
    border = scheme.outlineVariant,
    borderStrong = scheme.outline,
    accent = scheme.primary,
    onAccent = scheme.onPrimary,
    accentSoft = scheme.primaryContainer,
    textMain = scheme.onSurface,
    textDim = scheme.onSurfaceVariant,
    textFaint = scheme.onSurfaceVariant.copy(alpha = 0.82f),
    warn = if (darkTheme) Color(0xFFF2C94C) else Color(0xFF9A6B00),
    warnSoft = if (darkTheme) Color(0xFF3A3018) else Color(0xFFFFF1CC),
    danger = scheme.error,
    dangerSoft = scheme.errorContainer,
    info = scheme.tertiary,
    infoSoft = scheme.tertiaryContainer,
    success = if (darkTheme) Color(0xFF4DD0A8) else Color(0xFF0E8C6C),
    successSoft = if (darkTheme) Color(0xFF16382F) else Color(0xFFD3F1E7),
    scrim = scheme.scrim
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

    /** Standard Material 3 shape scale (4 / 8 / 12 / 16 / 28 dp). */
    val shapes = Shapes(
        extraSmall = RoundedCornerShape(4.dp),
        small = RoundedCornerShape(8.dp),
        medium = RoundedCornerShape(12.dp),
        large = RoundedCornerShape(16.dp),
        extraLarge = RoundedCornerShape(28.dp)
    )

    /** Standard Material 3 typography scale. */
    val typography = Typography(
        displaySmall = TextStyle(fontSize = 36.sp, lineHeight = 44.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.sp),
        headlineMedium = TextStyle(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        headlineSmall = TextStyle(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold),
        titleLarge = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.15.sp),
        titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.1.sp),
        bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.5.sp),
        bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.25.sp),
        bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.4.sp),
        labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.1.sp),
        labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp),
        labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp)
    )
}

val LocalAppColors = staticCompositionLocalOf {
    appColorsFrom(BrandDarkColorScheme, darkTheme = true)
}

/**
 * Applies the Material 3 theme, automatically adopting Android 12+ Material You
 * dynamic colors when available and falling back to the brand M3 palette on
 * desktop and older Android versions.
 */
@Composable
fun RsyncTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    darkTheme: Boolean = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    },
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    ApplyPlatformSystemBars(darkTheme)
    val scheme = (if (dynamicColor) platformDynamicColorScheme(darkTheme) else null)
        ?: if (darkTheme) BrandDarkColorScheme else BrandLightColorScheme
    val colors = appColorsFrom(scheme, darkTheme)
    CompositionLocalProvider(LocalAppColors provides colors) {
        MaterialTheme(
            colorScheme = scheme,
            typography = AppTheme.typography,
            shapes = AppTheme.shapes,
            content = content
        )
    }
}
