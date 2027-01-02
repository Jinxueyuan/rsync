package com.rsync.app.ui.screens.auth

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.rsync.app.t
import com.rsync.app.ui.components.BrandMark
import com.rsync.app.ui.theme.AppTheme
import com.rsync.app.ui.theme.ThemeMode

/** Cycles theme mode in System -> Light -> Dark -> System order. */
internal fun nextThemeMode(mode: ThemeMode): ThemeMode = when (mode) {
    ThemeMode.SYSTEM -> ThemeMode.LIGHT
    ThemeMode.LIGHT -> ThemeMode.DARK
    ThemeMode.DARK -> ThemeMode.SYSTEM
}

@Composable
internal fun CompactBrandHeader(
    language: String,
    themeMode: ThemeMode,
    onToggleLanguage: () -> Unit,
    onCycleThemeMode: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        BrandMark(size = 52.dp, iconSize = 28.dp)
        Spacer(Modifier.height(AppTheme.spacing.md))
        Text("rsync", style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(AppTheme.spacing.xs))
        Text(t("subtitle"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(AppTheme.spacing.sm))
        AuthQuickControls(
            language = language,
            themeMode = themeMode,
            onToggleLanguage = onToggleLanguage,
            onCycleThemeMode = onCycleThemeMode
        )
    }
}

@Composable
internal fun BrandPanel(
    modifier: Modifier,
    language: String,
    themeMode: ThemeMode,
    onToggleLanguage: () -> Unit,
    onCycleThemeMode: () -> Unit
) {
    Column(modifier, verticalArrangement = Arrangement.SpaceBetween) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BrandMark()
                Spacer(Modifier.width(AppTheme.spacing.md))
                Text("rsync", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
            }
            Spacer(Modifier.height(AppTheme.spacing.xl))
            Text(t("subtitle"), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(AppTheme.spacing.xl))
            FeatureRow(Icons.Rounded.Lock, t("vpn_note"))
        }
        AuthQuickControls(
            language = language,
            themeMode = themeMode,
            onToggleLanguage = onToggleLanguage,
            onCycleThemeMode = onCycleThemeMode
        )
    }
}

@Composable
private fun AuthQuickControls(
    language: String,
    themeMode: ThemeMode,
    onToggleLanguage: () -> Unit,
    onCycleThemeMode: () -> Unit
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onToggleLanguage) {
            Text(
                if (language == "zh") "English" else "中文",
                style = MaterialTheme.typography.labelMedium
            )
        }
        ThemeModeChipButton(mode = themeMode, onClick = onCycleThemeMode)
    }
}

@Composable
private fun ThemeModeChipButton(mode: ThemeMode, onClick: () -> Unit) {
    val (icon, labelKey) = when (mode) {
        ThemeMode.SYSTEM -> Icons.Rounded.BrightnessAuto to "theme_system"
        ThemeMode.LIGHT -> Icons.Rounded.LightMode to "theme_light"
        ThemeMode.DARK -> Icons.Rounded.DarkMode to "theme_dark"
    }
    TextButton(onClick = onClick) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(AppTheme.spacing.xs))
        Text(t(labelKey), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun FeatureRow(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Surface(
            modifier = Modifier.size(28.dp),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Spacer(Modifier.width(AppTheme.spacing.md))
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
    }
}
