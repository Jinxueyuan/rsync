package com.rsync.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import java.util.prefs.Preferences

private const val THEME_PREFS_NODE = "com/rsync/app/ui"
private const val THEME_MODE_KEY = "theme_mode"

actual val platformSupportsDynamicColor: Boolean = false

@Composable
actual fun platformDynamicColorScheme(darkTheme: Boolean): ColorScheme? = null

@Composable
actual fun rememberPlatformThemeMode(): Pair<ThemeMode, (ThemeMode) -> Unit> {
    val prefs = remember {
        runCatching { Preferences.userRoot().node(THEME_PREFS_NODE) }.getOrNull()
    }
    var mode by remember(prefs) {
        val raw = runCatching { prefs?.get(THEME_MODE_KEY, ThemeMode.SYSTEM.name) }.getOrNull()
        val parsed = runCatching { ThemeMode.valueOf(raw ?: ThemeMode.SYSTEM.name) }
            .getOrDefault(ThemeMode.SYSTEM)
        mutableStateOf(parsed)
    }
    return mode to { next ->
        mode = next
        runCatching { prefs?.put(THEME_MODE_KEY, next.name) }
    }
}

@Composable
actual fun rememberPlatformDynamicColor(): Pair<Boolean, (Boolean) -> Unit> = false to {}

@Composable
actual fun ApplyPlatformSystemBars(darkTheme: Boolean) {
    // Desktop windows manage their own title bar chrome.
}
