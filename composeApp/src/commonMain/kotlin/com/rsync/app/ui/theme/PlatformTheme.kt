package com.rsync.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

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
