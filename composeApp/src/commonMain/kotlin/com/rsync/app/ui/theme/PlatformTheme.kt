package com.rsync.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

/** Whether this platform supports Material You dynamic color (Android 12+). */
expect val platformSupportsDynamicColor: Boolean

/**
 * Returns a platform-native Material 3 dynamic [ColorScheme] when supported
 * (Android 12+ Material You), or `null` to fall back to the brand M3 palette.
 */
@Composable
expect fun platformDynamicColorScheme(darkTheme: Boolean): ColorScheme?

/**
 * Remembers and persists the user's [ThemeMode] preference using each
 * platform's lightweight UI preferences store (Android SharedPreferences /
 * Desktop java.util.prefs.Preferences).
 */
@Composable
expect fun rememberPlatformThemeMode(): Pair<ThemeMode, (ThemeMode) -> Unit>

/**
 * Remembers and persists whether Android 12+ Material You dynamic color is
 * enabled (defaults to `true` on supported devices; no-op on Desktop).
 */
@Composable
expect fun rememberPlatformDynamicColor(): Pair<Boolean, (Boolean) -> Unit>

/**
 * Synchronizes platform system bar (status bar & navigation bar) icon contrast
 * with the active [darkTheme] whenever the user overrides the system theme.
 */
@Composable
expect fun ApplyPlatformSystemBars(darkTheme: Boolean)
