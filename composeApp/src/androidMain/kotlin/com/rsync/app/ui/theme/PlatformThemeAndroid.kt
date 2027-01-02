package com.rsync.app.ui.theme

import android.content.Context
import android.graphics.Color
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit

private const val THEME_PREFS_NAME = "rsync_ui_prefs"
private const val THEME_MODE_KEY = "theme_mode"
private const val DYNAMIC_COLOR_KEY = "dynamic_color"

actual val platformSupportsDynamicColor: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

@Composable
actual fun platformDynamicColorScheme(darkTheme: Boolean): ColorScheme? {
    if (!platformSupportsDynamicColor) return null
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
        prefs.edit { putString(THEME_MODE_KEY, next.name) }
    }
}

@Composable
actual fun rememberPlatformDynamicColor(): Pair<Boolean, (Boolean) -> Unit> {
    if (!platformSupportsDynamicColor) return false to {}
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences(THEME_PREFS_NAME, Context.MODE_PRIVATE)
    }
    var enabled by remember(prefs) {
        mutableStateOf(prefs.getBoolean(DYNAMIC_COLOR_KEY, true))
    }
    return enabled to { next ->
        enabled = next
        prefs.edit { putBoolean(DYNAMIC_COLOR_KEY, next) }
    }
}

@Composable
actual fun ApplyPlatformSystemBars(darkTheme: Boolean) {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    SideEffect {
        val barStyle = if (darkTheme) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        activity.enableEdgeToEdge(
            statusBarStyle = barStyle,
            navigationBarStyle = barStyle
        )
    }
}
