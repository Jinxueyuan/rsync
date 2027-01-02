package com.rsync.app.ui.screens.vaults

import com.rsync.app.t
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.components.AppTextField
import com.rsync.app.ui.components.ConfirmDialog
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.components.StatusChip
import com.rsync.app.ui.components.Tone
import com.rsync.app.ui.components.formatBytes
import com.rsync.app.ui.components.monoStyle
import com.rsync.app.ui.components.relativeTime
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
import com.rsync.shared.crypto.PassphrasePolicy
import com.rsync.shared.protocol.VaultDto
import kotlinx.coroutines.launch

@Composable
internal fun VaultCard(
    vault: VaultDto,
    state: AppState,
    passphrase: String,
    onPassphraseChange: (String) -> Unit,
    controller: RsyncController
) {
    val scope = rememberCoroutineScope()
    var retention by remember(vault.id, vault.retentionDays) { mutableStateOf(vault.retentionDays.toString()) }
    var maxVersions by remember(vault.id, vault.maxVersions) { mutableStateOf(vault.maxVersions.toString()) }
    val unlocked = vault.id in state.unlockedVaultIds
    val syncing = vault.id in state.openVaults.map { it.id }
    var renaming by remember(vault.id) { mutableStateOf(false) }
    var nameDraft by remember(vault.id) { mutableStateOf(vault.name) }
    var advanced by remember(vault.id) { mutableStateOf(false) }
    var confirmDelete by remember(vault.id) { mutableStateOf(false) }
    var confirmPurge by remember(vault.id) { mutableStateOf(false) }
    var confirmEmptyTrash by remember(vault.id) { mutableStateOf(false) }
    var showRecover by remember(vault.id) { mutableStateOf(false) }
    var recoveryInput by remember(vault.id) { mutableStateOf("") }
    var recoverNewPass by remember(vault.id) { mutableStateOf("") }
    var oldPass by remember(vault.id) { mutableStateOf("") }
    var newPass by remember(vault.id) { mutableStateOf("") }
    var folder by remember(vault.id, state.folderPaths[vault.id]) {
        mutableStateOf(state.folderPaths[vault.id] ?: "")
    }

    if (confirmDelete) {
        ConfirmDialog(
            title = t("confirm_delete_title"),
            message = t("confirm_delete_message", vault.name),
            confirmLabel = t("delete_space"),
            dismissLabel = t("cancel"),
            onConfirm = {
                confirmDelete = false
                scope.launch { controller.deleteVault(vault) }
            },
            onDismiss = { confirmDelete = false }
        )
    }
    if (confirmPurge) {
        ConfirmDialog(
            title = t("confirm_purge_title"),
            message = t("confirm_purge_message", vault.name),
            confirmLabel = t("purge_history"),
            dismissLabel = t("cancel"),
            onConfirm = {
                confirmPurge = false
                scope.launch { controller.purgeHistory(vault, "all_history", dryRun = false) }
            },
            onDismiss = { confirmPurge = false }
        )
    }

    if (confirmEmptyTrash) {
        ConfirmDialog(
            title = t("trash_empty_confirm_title"),
            message = t("trash_empty_confirm_message", vault.name),
            confirmLabel = t("purge_deleted_only"),
            dismissLabel = t("cancel"),
            onConfirm = {
                confirmEmptyTrash = false
                scope.launch { controller.emptyTrash(vault.id) }
            },
            onDismiss = { confirmEmptyTrash = false }
        )
    }

    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = MaterialTheme.shapes.small,
                color = if (unlocked || syncing) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (unlocked || syncing) Icons.Rounded.LockOpen else Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = if (unlocked || syncing) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Spacer(Modifier.width(AppTheme.spacing.md))
            if (renaming) {
                AppTextField(
                    value = nameDraft,
                    onValueChange = { nameDraft = it },
                    label = t("new_name"),
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { renaming = false; nameDraft = vault.name }) {
                    Text(t("cancel"), style = MaterialTheme.typography.labelMedium)
                }
                Button(
                    onClick = {
                        renaming = false
                        scope.launch { controller.renameVault(vault, nameDraft) }
                    },
                    enabled = !state.busy && nameDraft.isNotBlank(),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.height(40.dp)
                ) {
                    Text(t("save"), style = MaterialTheme.typography.labelMedium)
                }
            } else {
                Column(Modifier.weight(1f)) {
                    Text(
                        vault.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        t("vault_meta", vault.id, vault.keyVersion, vault.fileCount, vault.versionCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (syncing) {
                    StatusChip(t("syncing_badge"), tone = Tone.Accent)
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                }
                if (unlocked) {
                    StatusChip(t("key_saved"), tone = Tone.Info)
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                }
                TextButton(onClick = { renaming = true; nameDraft = vault.name }) {
                    Icon(
                        Icons.Rounded.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(
                        t("rename"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Spacer(Modifier.height(AppTheme.spacing.md))
        Row(horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)) {
            StatCell(t("current"), formatBytes(vault.currentBytes))
            StatCell(t("history"), formatBytes(vault.historyBytes))
            StatCell(t("reclaiming"), formatBytes(vault.reclaimingBytes))
            StatCell(t("total"), formatBytes(vault.usedBytes), emphasised = true)
        }
        Spacer(Modifier.height(AppTheme.spacing.sm))
        Text(
            t("retention_line", vault.retentionDays, vault.maxVersions) + " · " +
                (vault.lastSyncedAt?.let { t("last_synced", relativeTime(it)) } ?: t("not_synced_yet")),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(AppTheme.spacing.lg))
        if (unlocked || syncing) {
            Button(
                onClick = {
                    // Navigation is the controller's job and happens only
                    // on success; a failed open stays on this tab.
                    scope.launch {
                        if (syncing) controller.setActiveVault(vault.id)
                        else controller.openWithStoredKey(vault)
                    }
                },
                enabled = !state.busy,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Text(
                    if (syncing) t("view_sync") else t("open_sync"),
                    style = MaterialTheme.typography.labelLarge
                )
            }
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppTextField(
                    value = passphrase,
                    onValueChange = onPassphraseChange,
                    label = t("e2ee_passphrase"),
                    modifier = Modifier.weight(1f),
                    leadingIcon = Icons.Rounded.Key,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done
                    )
                )
                Button(
                    onClick = {
                        val submittedPassphrase = passphrase
                        onPassphraseChange("")
                        scope.launch {
                            if (syncing) controller.setActiveVault(vault.id)
                            else controller.unlockAndOpen(vault, submittedPassphrase)
                        }
                    },
                    enabled = !state.busy,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.height(48.dp)
                ) {
                    Text(if (syncing) t("view_sync") else t("unlock_open"), style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        if (!unlocked && !syncing) {
            Spacer(Modifier.height(AppTheme.spacing.sm))
            TextButton(onClick = { showRecover = !showRecover }) {
                Text(t("recover_with_key"), style = MaterialTheme.typography.labelMedium)
            }
            if (showRecover) {
                Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)) {
                    AppTextField(
                        value = recoveryInput,
                        onValueChange = { recoveryInput = it },
                        label = t("recovery_key_input"),
                        modifier = Modifier.fillMaxWidth()
                    )
                    AppTextField(
                        value = recoverNewPass,
                        onValueChange = { recoverNewPass = it },
                        label = t("new_passphrase"),
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                    )
                    Button(
                        onClick = {
                            val rk = recoveryInput; val np = recoverNewPass
                            recoveryInput = ""; recoverNewPass = ""; showRecover = false
                            scope.launch { controller.recoverWithRecoveryKey(vault.id, rk, np) }
                        },
                        enabled = !state.busy && recoveryInput.isNotBlank() && recoverNewPass.isNotEmpty(),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                    ) { Text(t("recover_with_key")) }
                }
            }
        }

        if (unlocked || syncing) {
            Spacer(Modifier.height(AppTheme.spacing.md))
            val safUri = state.safFolders[vault.id]
            if (safUri != null) {
                // SAF-bound (Android): folderPaths shows the tree URI,
                // which is not an editable filesystem path. Binding /
                // unbinding lives on the Sync tab; the mirror root is
                // managed by the bridge.
                Column {
                    Text(
                        t("saf_folder_title"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        safUri,
                        style = monoStyle(11.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AppTextField(
                        value = folder,
                        onValueChange = { folder = it },
                        label = t("sync_root"),
                        modifier = Modifier.weight(1f),
                        leadingIcon = Icons.Rounded.FolderOpen
                    )
                    FilledTonalButton(
                        onClick = { scope.launch { controller.changeFolder(vault.id, folder) } },
                        enabled = !state.busy && folder.isNotBlank(),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text(t("change_dir"), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        Spacer(Modifier.height(AppTheme.spacing.md))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(AppTheme.spacing.xs))
        val advancedStateLabel = if (advanced) t("collapse") else t("expand")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .clickable(role = Role.Button) { advanced = !advanced }
                .semantics { stateDescription = advancedStateLabel }
                .padding(vertical = AppTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Rounded.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(AppTheme.spacing.sm))
            Text(
                t("policy_section"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Icon(
                Icons.Rounded.ExpandMore,
                contentDescription = if (advanced) t("collapse") else t("expand"),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp).rotate(if (advanced) 180f else 0f)
            )
        }

        AnimatedVisibility(
            visible = advanced,
            enter = fadeIn(tween(AppTheme.motion.fast)) + expandVertically(tween(AppTheme.motion.normal)),
            exit = fadeOut(tween(AppTheme.motion.fast)) + shrinkVertically(tween(AppTheme.motion.normal))
        ) {
            Column(
                modifier = Modifier.padding(top = AppTheme.spacing.sm),
                verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AppTextField(
                        value = retention,
                        onValueChange = { retention = it.filter { c -> c.isDigit() } },
                        label = t("retention_days"),
                        modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Next
                        )
                    )
                    AppTextField(
                        value = maxVersions,
                        onValueChange = { maxVersions = it.filter { c -> c.isDigit() } },
                        label = t("max_versions"),
                        modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done
                        )
                    )
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                val r = retention.toIntOrNull() ?: return@launch
                                val m = maxVersions.toIntOrNull() ?: return@launch
                                controller.updatePolicy(vault, r, m)
                            }
                        },
                        enabled = !state.busy,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text(t("save_policy"), style = MaterialTheme.typography.labelMedium)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)) {
                    OutlinedButton(
                        onClick = { scope.launch { controller.purgeHistory(vault, "all_history", dryRun = true) } },
                        enabled = !state.busy,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.height(40.dp)
                    ) {
                        Icon(Icons.Rounded.CleaningServices, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(AppTheme.spacing.xs))
                        Text(t("estimate_purge"), style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { confirmPurge = true },
                        enabled = !state.busy,
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier.height(40.dp)
                    ) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(AppTheme.spacing.xs))
                        Text(t("purge_history"), style = MaterialTheme.typography.labelMedium)
                    }
                }
                // Emptying the trash is irreversible: always confirm
                // (this used to fire deleted_only purge on a bare tap).
                TextButton(
                    onClick = { confirmEmptyTrash = true },
                    enabled = !state.busy,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("purge_deleted_only"), style = MaterialTheme.typography.labelMedium)
                }
                if (state.trashStepUpRetryVaultId == vault.id) {
                    Text(
                        t("err_step_up_required"),
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.warn
                    )
                    TextButton(
                        onClick = { scope.launch { controller.emptyTrash(vault.id) } },
                        enabled = !state.busy
                    ) {
                        Text(t("trash_step_up_retry"), style = MaterialTheme.typography.labelMedium)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SectionHeader(title = t("key_section"))
                Text(
                    if (state.vaultKeyInfo[vault.id]?.hasRecoveryEnvelope == true) t("has_recovery") else t("no_recovery"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FilledTonalButton(
                    onClick = { scope.launch { controller.enrollRecoveryKey(vault.id, passphrase.ifBlank { null }) } },
                    enabled = !state.busy,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.height(40.dp)
                ) { Text(t("enroll_recovery"), style = MaterialTheme.typography.labelMedium) }
                AppTextField(
                    value = oldPass,
                    onValueChange = { oldPass = it },
                    label = t("old_passphrase"),
                    modifier = Modifier.fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                )
                AppTextField(
                    value = newPass,
                    onValueChange = { newPass = it },
                    label = t("new_passphrase"),
                    modifier = Modifier.fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                )
                if (newPass.isNotEmpty() && !PassphrasePolicy.assess(newPass).acceptableForNew) {
                    Text(
                        t("passphrase_weak_hint"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                FilledTonalButton(
                    onClick = {
                        val o = oldPass; val n = newPass; oldPass = ""; newPass = ""
                        scope.launch { controller.changePassphrase(vault.id, o, n) }
                    },
                    enabled = !state.busy && oldPass.isNotEmpty() && newPass.isNotEmpty(),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.height(40.dp)
                ) { Text(t("change_passphrase"), style = MaterialTheme.typography.labelMedium) }
                TextButton(
                    onClick = { confirmDelete = true },
                    enabled = !state.busy,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("delete_space"), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String, emphasised: Boolean = false) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            value,
            style = MaterialTheme.typography.titleSmall,
            color = if (emphasised) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
