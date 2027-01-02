package com.rsync.app.ui.screens.settings

import com.rsync.app.AndroidBackgroundSyncSection
import com.rsync.app.t
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.components.ConfirmDialog
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.components.monoStyle
import com.rsync.app.ui.theme.AppTheme
import com.rsync.app.ui.theme.LocalThemeMode
import com.rsync.app.ui.theme.ThemeMode
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
import com.rsync.shared.platformName
import kotlinx.coroutines.launch

/** Appearance, language selection, application info, security switches and sign-out. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    val themeModeState = LocalThemeMode.current
    var confirmLogout by remember { mutableStateOf(false) }
    var confirmLock by remember { mutableStateOf(false) }

    if (confirmLogout) {
        ConfirmDialog(
            title = t("confirm_logout_title"),
            message = t("confirm_logout_message"),
            confirmLabel = t("logout"),
            dismissLabel = t("cancel"),
            onConfirm = {
                confirmLogout = false
                scope.launch { controller.logout() }
            },
            onDismiss = { confirmLogout = false }
        )
    }

    if (confirmLock) {
        ConfirmDialog(
            title = t("confirm_lock_title"),
            message = t("confirm_lock_message"),
            confirmLabel = t("lock_vaults"),
            dismissLabel = t("cancel"),
            onConfirm = {
                confirmLock = false
                scope.launch { controller.lockVaults() }
            },
            onDismiss = { confirmLock = false }
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)
    ) {
        AppCard {
            SectionHeader(title = t("theme_mode"))
            Spacer(Modifier.height(AppTheme.spacing.md))
            val themeOptions = listOf(
                Triple(ThemeMode.SYSTEM, t("theme_system"), Icons.Rounded.BrightnessAuto),
                Triple(ThemeMode.LIGHT, t("theme_light"), Icons.Rounded.LightMode),
                Triple(ThemeMode.DARK, t("theme_dark"), Icons.Rounded.DarkMode)
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                themeOptions.forEachIndexed { index, (mode, label, icon) ->
                    SegmentedButton(
                        selected = themeModeState.mode == mode,
                        onClick = { themeModeState.onModeChange(mode) },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = themeOptions.size
                        ),
                        icon = {
                            SegmentedButtonDefaults.Icon(active = themeModeState.mode == mode) {
                                Icon(
                                    icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(SegmentedButtonDefaults.IconSize)
                                )
                            }
                        }
                    ) {
                        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (themeModeState.supportsDynamicColor) {
                Spacer(Modifier.height(AppTheme.spacing.md))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = {
                        Text(
                            t("dynamic_color_title"),
                            style = MaterialTheme.typography.titleSmall
                        )
                    },
                    supportingContent = {
                        Text(
                            t("dynamic_color_note"),
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    trailingContent = {
                        Switch(
                            checked = themeModeState.dynamicColor,
                            onCheckedChange = themeModeState.onDynamicColorChange
                        )
                    }
                )
            }
        }

        AppCard {
            SectionHeader(title = t("language"))
            Spacer(Modifier.height(AppTheme.spacing.md))
            val langOptions = listOf(
                "zh" to t("lang_zh"),
                "en" to t("lang_en")
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                langOptions.forEachIndexed { index, (code, label) ->
                    SegmentedButton(
                        selected = state.language == code,
                        onClick = { controller.setLanguage(code) },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = langOptions.size
                        )
                    ) {
                        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        AppCard(contentPadding = PaddingValues(top = AppTheme.spacing.lg, bottom = AppTheme.spacing.xs)) {
            SectionHeader(
                title = t("settings_info"),
                modifier = Modifier.padding(horizontal = AppTheme.spacing.lg)
            )
            Spacer(Modifier.height(AppTheme.spacing.sm))
            InfoListItem(Icons.Rounded.Person, t("current_account", state.email))
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = AppTheme.spacing.lg),
                color = MaterialTheme.colorScheme.outlineVariant
            )
            InfoListItem(Icons.Rounded.Smartphone, t("settings_device", state.deviceId), mono = true)
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = AppTheme.spacing.lg),
                color = MaterialTheme.colorScheme.outlineVariant
            )
            InfoListItem(Icons.Rounded.Dns, t("settings_server", state.baseUrl), mono = true)
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = AppTheme.spacing.lg),
                color = MaterialTheme.colorScheme.outlineVariant
            )
            InfoListItem(Icons.Rounded.Shield, t("settings_version"))
        }

        AppCard(contentPadding = PaddingValues(AppTheme.spacing.lg)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Rounded.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(AppTheme.spacing.sm))
                Text(
                    t("auth_note"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        AppCard(contentPadding = PaddingValues(vertical = AppTheme.spacing.xs)) {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                headlineContent = {
                    Text(
                        t("require_passphrase_start"),
                        style = MaterialTheme.typography.titleSmall
                    )
                },
                supportingContent = {
                    Text(
                        t("require_passphrase_start_note"),
                        style = MaterialTheme.typography.bodySmall
                    )
                },
                trailingContent = {
                    Switch(
                        checked = state.requirePassphraseOnStart,
                        onCheckedChange = { controller.setRequirePassphraseOnStart(it) }
                    )
                }
            )
        }

        // Android-only foreground-service settings; the desktop actual
        // renders nothing, and the gate keeps its empty slot (and the
        // column spacing around it) off desktop entirely.
        if (platformName() == "android") {
            AndroidBackgroundSyncSection(controller, state)
        }

        FilledTonalButton(
            onClick = { confirmLock = true },
            shape = MaterialTheme.shapes.small,
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = AppTheme.colors.warnSoft,
                contentColor = AppTheme.colors.warn
            ),
            modifier = Modifier.fillMaxWidth().height(48.dp)
        ) {
            Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(AppTheme.spacing.sm))
            Text(t("lock_vaults"), style = MaterialTheme.typography.labelLarge)
        }

        OutlinedButton(
            onClick = { confirmLogout = true },
            shape = MaterialTheme.shapes.small,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.error
            ),
            modifier = Modifier.fillMaxWidth().height(48.dp)
        ) {
            Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(AppTheme.spacing.sm))
            Text(t("logout"), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun InfoListItem(icon: ImageVector, text: String, mono: Boolean = false) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        },
        headlineContent = {
            Text(
                text,
                style = if (mono) monoStyle(12.sp) else MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    )
}
