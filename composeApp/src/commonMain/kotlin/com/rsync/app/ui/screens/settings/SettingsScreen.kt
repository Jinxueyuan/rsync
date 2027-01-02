package com.rsync.app.ui.screens.settings

import com.rsync.app.AndroidBackgroundSyncSection
import com.rsync.app.t
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.theme.AppTheme
import com.rsync.app.ui.components.ConfirmDialog
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.components.monoStyle
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
import com.rsync.shared.platformName
import kotlinx.coroutines.launch

/** Language selection, application info and sign-out. */
@Composable
fun SettingsScreen(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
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
            SectionHeader(title = t("language"))
            Spacer(Modifier.height(AppTheme.spacing.md))
            Row(
                horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
                modifier = Modifier.selectableGroup()
            ) {
                LanguageOption(
                    label = t("lang_zh"),
                    selected = state.language == "zh",
                    onClick = { controller.setLanguage("zh") }
                )
                LanguageOption(
                    label = t("lang_en"),
                    selected = state.language == "en",
                    onClick = { controller.setLanguage("en") }
                )
            }
        }

        AppCard(contentPadding = PaddingValues(AppTheme.spacing.lg)) {
            SectionHeader(title = t("settings_info"))
            Spacer(Modifier.height(AppTheme.spacing.md))
            InfoRow(Icons.Rounded.Person, t("current_account", state.email))
            InfoRow(Icons.Rounded.Smartphone, t("settings_device", state.deviceId), mono = true)
            InfoRow(Icons.Rounded.Dns, t("settings_server", state.baseUrl), mono = true)
            InfoRow(Icons.Rounded.Shield, t("settings_version"))
        }

        AppCard(contentPadding = PaddingValues(AppTheme.spacing.lg)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Info, contentDescription = null, tint = AppTheme.colors.textDim, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(AppTheme.spacing.sm))
                Text(
                    t("auth_note"),
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.textDim,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        AppCard(contentPadding = PaddingValues(AppTheme.spacing.lg)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t("require_passphrase_start"), style = MaterialTheme.typography.titleSmall, color = AppTheme.colors.textMain)
                    Text(t("require_passphrase_start_note"), style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.textDim)
                }
                Switch(
                    checked = state.requirePassphraseOnStart,
                    onCheckedChange = { controller.setRequirePassphraseOnStart(it) }
                )
            }
        }

        // Android-only foreground-service settings; the desktop actual
        // renders nothing, and the gate keeps its empty slot (and the
        // column spacing around it) off desktop entirely.
        if (platformName() == "android") {
            AndroidBackgroundSyncSection(controller, state)
        }

        OutlinedButton(
            onClick = { confirmLock = true },
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth().height(48.dp)
        ) {
            Icon(Icons.Rounded.Lock, contentDescription = null, tint = AppTheme.colors.warn, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(AppTheme.spacing.sm))
            Text(t("lock_vaults"), style = MaterialTheme.typography.labelLarge, color = AppTheme.colors.warn)
        }

        OutlinedButton(
            onClick = { confirmLogout = true },
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth().height(48.dp)
        ) {
            Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = null, tint = AppTheme.colors.danger, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(AppTheme.spacing.sm))
            Text(t("logout"), style = MaterialTheme.typography.labelLarge, color = AppTheme.colors.danger)
        }
    }
}

@Composable
private fun LanguageOption(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = MaterialTheme.shapes.small
    Row(
        modifier = Modifier
            .height(44.dp)
            .clip(shape)
            .background(if (selected) AppTheme.colors.accentSoft else AppTheme.colors.surfaceSunken)
            .border(
                1.dp,
                if (selected) AppTheme.colors.accent else AppTheme.colors.border,
                shape
            )
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = AppTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Rounded.Language,
            contentDescription = null,
            tint = if (selected) AppTheme.colors.accent else AppTheme.colors.textDim,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(AppTheme.spacing.sm))
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) AppTheme.colors.accent else AppTheme.colors.textMain
        )
    }
}

@Composable
private fun InfoRow(icon: ImageVector, text: String, mono: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = AppTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = AppTheme.colors.textFaint, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(AppTheme.spacing.md))
        Text(
            text,
            style = if (mono) monoStyle(12.sp) else MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.textDim,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
