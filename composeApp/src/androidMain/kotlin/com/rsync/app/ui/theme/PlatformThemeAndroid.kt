package com.rsync.app.ui.theme

import android.content.Context
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

private const val THEME_PREFS_NAME = "rsync_ui_prefs"
private const val THEME_MODE_KEY = "theme_mode"

@Composable
actual fun platformDynamicColorScheme(darkTheme: Boolean): ColorScheme? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    val context = LocalContext.current
    return if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
}

@Composable
actual fun rememberPlatformThemeMode(): Pair<ThemeMode, (ThemeMode) -> Unit> {
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences(THEME_PREFS_NAME, Context.MODE_PRIVATE)
    }
    var mode by remember(prefs) {
        val raw = prefs.getString(THEME_MODE_KEY, ThemeMode.SYSTEM.name)
        val parsed = runCatching { ThemeMode.valueOf(raw ?: ThemeMode.SYSTEM.name) }
            .getOrDefault(ThemeMode.SYSTEM)
        mutableStateOf(parsed)
    }
    return mode to { next ->
        mode = next
        prefs.edit().putString(THEME_MODE_KEY, next.name).apply()
    }
}
