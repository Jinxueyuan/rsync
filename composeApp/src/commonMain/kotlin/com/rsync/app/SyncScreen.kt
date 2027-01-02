package com.rsync.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.AppCard
import com.rsync.app.ui.AppTextField
import com.rsync.app.ui.ConfirmDialog
import com.rsync.app.ui.AppTheme
import com.rsync.app.ui.EmptyStateView
import com.rsync.app.ui.SectionHeader
import com.rsync.app.ui.StatusChip
import com.rsync.app.ui.Tone
import com.rsync.app.ui.UsageMeter
import com.rsync.app.ui.formatBytes
import com.rsync.app.ui.monoStyle
import com.rsync.app.ui.relativeTime
import com.rsync.shared.app.AppState
import com.rsync.shared.app.MainTab
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.SyncFileEntry
import com.rsync.shared.app.TrashEntry
import com.rsync.shared.platformName
import kotlinx.coroutines.launch

/**
 * Realtime sync view: quota meter, open spaces with on/off switches, and the active vault's file
 * list and live event stream, as sections of one lazy list.
 */
@Composable
fun SyncScreen(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    val activeId = state.activeVaultId ?: state.selectedVault?.id
    val vault = state.selectedVault
    val vaultFiles = remember(state.files, activeId) { state.files.filter { it.vaultId == activeId } }
    var renameTarget by remember { mutableStateOf<TrashEntry?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var confirmEmptyTrash by remember { mutableStateOf(false) }
    // Load the active vault's recycle bin once per vault; refresh /
    // load-more are explicit actions below.
    LaunchedEffect(activeId, state.trashVaultId) {
        if (activeId != null && state.trashVaultId != activeId) {
            controller.loadTrash(activeId)
        }
    }
    // A restore that hit path_conflict opens rename-restore for that
    // entry with a suggested non-conflicting name.
    LaunchedEffect(state.trashConflictFileId) {
        val conflictId = state.trashConflictFileId ?: return@LaunchedEffect
        val entry = state.trashItems.firstOrNull { it.fileId == conflictId }
            ?: return@LaunchedEffect
        renameTarget = entry
        renameDraft = entry.path?.let { suggestedRestorePath(it) } ?: ""
    }
    val usage = remember(state.vaults) {
        Triple(
            state.vaults.sumOf { it.currentBytes },
            state.vaults.sumOf { it.historyBytes },
            state.vaults.sumOf { it.reclaimingBytes }
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(t("trash_restore_rename")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)) {
                    Text(
                        t("trash_restore_rename_note"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = AppTheme.colors.textDim
                    )
                    AppTextField(
                        value = renameDraft,
                        onValueChange = { renameDraft = it },
                        label = t("trash_new_path"),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val vaultId = activeId
                        val draft = renameDraft
                        renameTarget = null
                        if (vaultId != null) {
                            scope.launch {
                                controller.restoreTrashItem(vaultId, target.fileId, draft)
                            }
                        }
                    },
                    enabled = !state.busy && renameDraft.isNotBlank()
                ) { Text(t("trash_restore")) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text(t("cancel")) }
            }
        )
    }
    if (confirmEmptyTrash && vault != null) {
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

    // Whole page is one LazyColumn: quota, open spaces, files and events
    // are sections/items of the same list, so there is no nested
    // same-direction scrolling and long file/event lists stay lazy.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)
    ) {
        item(key = "quota") {
            AppCard {
                SectionHeader(title = t("total_capacity"))
                Spacer(Modifier.height(AppTheme.spacing.md))
                UsageMeter(
                    usedBytes = state.totalUsedBytes,
                    quotaBytes = state.quotaBytes,
                    currentBytes = usage.first,
                    historyBytes = usage.second,
                    reclaimingBytes = usage.third,
                    labels = Triple(t("current"), t("history"), t("reclaiming"))
                )
            }
        }

        item(key = "spaces-header") {
            SectionHeader(
                title = t("syncing_spaces"),
                subtitle = if (state.openVaults.isEmpty()) t("no_syncing") else null
            )
        }
        items(state.openVaults, key = { it.id }) { open ->
            OpenVaultCard(
                name = open.name,
                statusRaw = state.syncStatuses[open.id] ?: "",
                active = open.id == activeId,
                busy = state.busy,
                paused = state.syncPaused,
                onToggle = { checked ->
                    if (checked) scope.launch { controller.retryVault(open.id) }
                    else controller.stopVault(open.id)
                },
                onSelect = { controller.setActiveVault(open.id) }
            )
        }

        if (state.openVaults.isNotEmpty() || state.syncPaused) {
            item(key = "sync-actions") {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = { controller.setSyncPaused(!state.syncPaused) },
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.weight(1f).height(44.dp)
                    ) {
                        Icon(
                            if (state.syncPaused) {
                                Icons.Rounded.PlayArrow
                            } else {
                                Icons.Rounded.Pause
                            },
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(AppTheme.spacing.xs))
                        Text(
                            if (state.syncPaused) t("sync_resume") else t("sync_pause"),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Button(
                        onClick = { controller.syncNow() },
                        enabled = !state.syncPaused,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.weight(1f).height(44.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(AppTheme.spacing.xs))
                        Text(t("sync_now"), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        // Android SAF folder binding for the active space. Desktop
        // syncs a plain path (Spaces tab) and has no SAF row.
        if (platformName() == "android" && vault != null) {
            item(key = "saf-folder") {
                SafFolderCard(
                    safUri = state.safFolders[vault.id],
                    busy = state.busy,
                    onPicked = { uri ->
                        scope.launch { controller.setSafFolder(vault.id, uri) }
                    },
                    onClear = {
                        scope.launch { controller.setSafFolder(vault.id, null) }
                    }
                )
            }
        }

        if (activeId == null || vault == null) {
            item(key = "no-active") {
                AppCard {
                    EmptyStateView(
                        icon = Icons.Rounded.CloudOff,
                        title = t("no_active_vault_title"),
                        message = t("no_active_vault_desc"),
                        actionLabel = t("open_a_space"),
                        onAction = { controller.selectTab(MainTab.SPACES) }
                    )
                }
            }
        } else {
            item(key = "files-header") {
                FilesHeader(
                    vaultName = vault.name,
                    files = vaultFiles,
                    busy = state.busy || state.syncPaused,
                    onFullResync = {
                        scope.launch { controller.forceFullResync(vault.id) }
                    }
                )
            }
            val skippedCount = state.skippedChangesByVault[vault.id] ?: 0
            if (skippedCount > 0) {
                item(key = "skipped-changes-banner") {
                    AppCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)
                        ) {
                            Text(
                                t("skipped_changes_banner", skippedCount),
                                style = MaterialTheme.typography.bodySmall,
                                color = AppTheme.colors.warn,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    scope.launch { controller.forceFullResync(vault.id) }
                                },
                                enabled = !state.busy && !state.syncPaused
                            ) {
                                Text(
                                    t("full_resync"),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = AppTheme.colors.accent
                                )
                            }
                        }
                    }
                }
            }
            if (vaultFiles.isEmpty()) {
                item(key = "files-empty") {
                    EmptyStateView(
                        icon = Icons.Rounded.FolderOpen,
                        title = t("no_files_title"),
                        message = t("empty_dir")
                    )
                }
            } else {
                items(vaultFiles, key = { it.fileId }) { entry ->
                    FileRow(entry)
                }
            }
            item(key = "trash-header") {
                SectionHeader(
                    title = t("trash_title"),
                    subtitle = t(
                        "trash_n",
                        if (state.trashVaultId == vault.id) state.trashItems.size else 0
                    ),
                    action = {
                        Row {
                            TextButton(
                                onClick = { scope.launch { controller.loadTrash(vault.id) } },
                                enabled = !state.busy
                            ) {
                                Icon(
                                    Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                    tint = AppTheme.colors.accent
                                )
                                Spacer(Modifier.width(AppTheme.spacing.xs))
                                Text(
                                    t("trash_refresh"),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = AppTheme.colors.accent
                                )
                            }
                            TextButton(
                                onClick = { confirmEmptyTrash = true },
                                enabled = !state.busy && state.trashVaultId == vault.id &&
                                    state.trashItems.isNotEmpty()
                            ) {
                                Icon(
                                    Icons.Rounded.DeleteSweep,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                    tint = AppTheme.colors.danger
                                )
                                Spacer(Modifier.width(AppTheme.spacing.xs))
                                Text(
                                    t("purge_deleted_only"),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = AppTheme.colors.danger
                                )
                            }
                        }
                    }
                )
            }
            if (state.trashStepUpRetryVaultId == vault.id) {
                item(key = "trash-step-up") {
                    Column {
                        Text(
                            t("err_step_up_required"),
                            style = MaterialTheme.typography.bodySmall,
                            color = AppTheme.colors.warn
                        )
                        TextButton(
                            onClick = { scope.launch { controller.emptyTrash(vault.id) } },
                            enabled = !state.busy
                        ) {
                            Text(
                                t("trash_step_up_retry"),
                                style = MaterialTheme.typography.labelMedium,
                                color = AppTheme.colors.accent
                            )
                        }
                    }
                }
            }
            if (state.trashVaultId == vault.id && state.trashItems.isEmpty()) {
                item(key = "trash-empty") {
                    EmptyStateView(
                        icon = Icons.Rounded.History,
                        title = t("trash_title"),
                        message = t("trash_empty_desc")
                    )
                }
            } else if (state.trashVaultId == vault.id) {
                items(state.trashItems, key = { "trash-" + it.fileId }) { entry ->
                    TrashRow(
                        entry = entry,
                        busy = state.busy,
                        onRestore = {
                            scope.launch { controller.restoreTrashItem(vault.id, entry.fileId) }
                        },
                        onRenameRestore = {
                            renameTarget = entry
                            renameDraft = entry.path?.let { suggestedRestorePath(it) } ?: ""
                        }
                    )
                }
                if (state.trashHasMore) {
                    item(key = "trash-more") {
                        OutlinedButton(
                            onClick = {
                                scope.launch { controller.loadTrash(vault.id, append = true) }
                            },
                            enabled = !state.busy,
                            modifier = Modifier.fillMaxWidth().height(44.dp),
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(t("trash_load_more"), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            item(key = "events-header") {
                SectionHeader(title = t("events_title"))
            }
            if (state.events.isEmpty()) {
                item(key = "events-empty") {
                    EmptyStateView(
                        icon = Icons.Rounded.CloudSync,
                        title = t("no_events_title"),
                        message = t("waiting_events")
                    )
                }
            } else {
                // Events have no stable id; index+content keeps keys
                // unique even when identical lines repeat.
                itemsIndexed(
                    state.events.take(40),
                    key = { index, event -> "$index-${event.hashCode()}" }
                ) { _, event ->
                    Text(
                        eventLabel(event),
                        style = monoStyle(11.sp),
                        color = AppTheme.colors.textDim,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * Android SAF folder binding for the active space: shows the bound
 * tree URI (or that none is bound), the picker, and unbind. Files are
 * kept on both sides when unbinding — only the bridge stops.
 */
@Composable
private fun SafFolderCard(
    safUri: String?,
    busy: Boolean,
    onPicked: (String) -> Unit,
    onClear: () -> Unit
) {
    AppCard {
        SectionHeader(title = t("saf_folder_title"))
        Spacer(Modifier.height(AppTheme.spacing.sm))
        Text(
            safUri ?: t("saf_folder_none"),
            style = monoStyle(11.sp),
            color = if (safUri != null) AppTheme.colors.textMain else AppTheme.colors.textDim,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(AppTheme.spacing.xs))
        Text(
            t("saf_folder_note"),
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.textDim
        )
        Spacer(Modifier.height(AppTheme.spacing.md))
        Row(
            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SafFolderPickerButton(enabled = !busy, onPicked = onPicked)
            if (safUri != null) {
                TextButton(onClick = onClear, enabled = !busy) {
                    Text(
                        t("saf_folder_clear"),
                        style = MaterialTheme.typography.labelMedium,
                        color = AppTheme.colors.danger
                    )
                }
            }
        }
    }
}

/**
 * One syncing space: name, on/off switch and a status strip along the bottom edge. Tapping the
 * card makes it the active space whose files and events are shown below.
 */
@Composable
private fun OpenVaultCard(
    name: String,
    statusRaw: String,
    active: Boolean,
    busy: Boolean,
    paused: Boolean,
    onToggle: (Boolean) -> Unit,
    onSelect: () -> Unit
) {
    val colors = AppTheme.colors
    val stopped = statusRaw == "stopped"
    val tone = if (paused) Tone.Warn else statusTone(statusRaw)
    val toneColor = when (tone) {
        Tone.Accent, Tone.Success -> colors.accent
        Tone.Warn -> colors.warn
        Tone.Danger -> colors.danger
        Tone.Info -> colors.info
        Tone.Neutral -> colors.textDim
    }
    val toneContainer = when (tone) {
        Tone.Accent, Tone.Success -> colors.accentSoft
        Tone.Warn -> colors.warnSoft
        Tone.Danger -> colors.dangerSoft
        Tone.Info -> colors.infoSoft
        Tone.Neutral -> colors.surfaceAlt
    }
    AppCard(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = active, enabled = !busy, role = Role.Tab) { onSelect() }
            .semantics { this.selected = active },
        contentPadding = PaddingValues(start = AppTheme.spacing.lg, end = AppTheme.spacing.md, top = AppTheme.spacing.md, bottom = AppTheme.spacing.md),
        borderColor = if (active) colors.accent.copy(alpha = 0.55f) else colors.border,
        footer = {
            Column {
                Box(Modifier.fillMaxWidth().height(2.dp).background(toneColor))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(toneContainer)
                        .padding(horizontal = AppTheme.spacing.lg, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(toneColor))
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(
                        if (paused) t("sync_paused") else statusLabel(statusRaw),
                        style = MaterialTheme.typography.labelSmall,
                        color = toneColor,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (active) {
                        Text(
                            t("viewing"),
                            style = MaterialTheme.typography.labelSmall,
                            color = toneColor,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                name,
                style = MaterialTheme.typography.titleSmall,
                color = colors.textMain,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Switch(
                checked = !stopped,
                onCheckedChange = onToggle,
                enabled = !busy,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = colors.accent,
                    checkedThumbColor = colors.onAccent,
                    uncheckedTrackColor = colors.surfaceAlt,
                    uncheckedThumbColor = colors.textDim,
                    uncheckedBorderColor = colors.borderStrong
                )
            )
        }
    }
}

/** Color tone for a raw engine status. */
private fun statusTone(raw: String): Tone = when {
    raw.isBlank() || raw == "stopped" -> Tone.Neutral
    raw.contains("failed") || raw.startsWith("conflict") || raw.startsWith("delete_conflict") ||
        raw.startsWith("scan_delete_aborted") || raw.startsWith("root_missing") ||
        raw.startsWith("root_unreadable") -> Tone.Danger
    raw == "preparing" || raw == "ws:connecting" -> Tone.Warn
    else -> Tone.Accent
}

/**
 * Maps raw engine status strings (for example `ws:synced` or `uploaded:notes.txt`) to readable
 * labels, falling back to the raw value for anything unknown.
 */
@Composable
private fun statusLabel(raw: String): String {
    if (raw.isBlank()) return t("sync_status_idle")
    val head = raw.substringBefore(':')
    val tail = raw.substringAfter(':', missingDelimiterValue = "")
    return when (head) {
        "stopped" -> t("sync_off")
        "paused" -> t("sync_paused")
        "sync_now" -> t("status_sync_now")
        "preparing" -> t("status_preparing")
        "ws" -> when (tail) {
            "connecting" -> t("status_connecting")
            "connected" -> t("status_connected")
            "synced" -> t("status_synced")
            else -> raw
        }
        "started" -> t("status_started")
        "already_started" -> t("status_already_started")
        "uploaded" -> t("status_uploaded", tail)
        "downloaded" -> t("status_downloaded", tail)
        "deleted" -> t("status_deleted", tail)
        "renamed" -> t("status_renamed", tail)
        "merged" -> t("status_merged", tail)
        "conflict" -> t("status_conflict", tail)
        "delete_conflict" -> t("status_delete_conflict", tail)
        "scan_delete_aborted" -> t("status_scan_delete_aborted")
        "root_missing" -> t("status_root_missing")
        "root_unreadable" -> t("status_root_unreadable")
        "saf_synced" -> t("status_saf_synced", tail)
        "saf_conflict" -> t("status_saf_conflict", tail)
        "saf_permission_lost" -> t("status_saf_permission_lost")
        "saf_unavailable" -> t("status_saf_unavailable")
        "saf_mass_delete_guard" -> t("status_saf_mass_delete_guard")
        "quota_exceeded" -> t("status_quota_exceeded")
        "rate_limited" -> t("status_rate_limited")
        "upload_paused" -> t("status_upload_paused", tail)
        "delete_paused" -> t("status_delete_paused", tail)
        "full_resync_started" -> t("status_full_resync")
        "session_revoked" -> t("status_session_revoked")
        "vault_deleted" -> t("status_vault_deleted")
        "symlink_skipped" -> t("status_symlink_skipped", tail)
        "path_normalized" -> t("status_path_normalized", tail)
        "change_skipped" -> t("status_change_skipped")
        "missing_blobs_repair" -> t("status_missing_blobs_repair", tail)
        "path_collision", "path_case_collision" -> t("status_path_collision", tail)
        else -> when {
            // Transport failures arrive as *_failed:<localized message>
            // (older builds embedded raw Ktor text); never show either
            // verbatim — map to a localized, actionable label.
            raw.contains("网络连接超时") || raw.contains("Socket timeout") ||
                raw.contains("network_timeout") ->
                t("status_failed", t("status_network_timeout"))
            raw.contains("网络连接失败") || raw.contains("network_error") ->
                t("status_failed", t("status_network_error"))
            head.endsWith("_failed") -> t("status_generic_failed")
            else -> raw
        }
    }
}

/**
 * Localizes one realtime-event line (`[vault name] raw-event`) by the
 * UI language: the vault name is kept verbatim, the event type goes
 * through [statusLabel], and unknown events degrade to the raw line.
 */
@Composable
private fun eventLabel(raw: String): String {
    if (!raw.startsWith("[")) return statusLabel(raw)
    val close = raw.indexOf("] ")
    if (close < 0) return raw
    val vaultName = raw.substring(1, close)
    val event = raw.substring(close + 2)
    return "[$vaultName] " + statusLabel(event)
}

@Composable
private fun FilesHeader(
    vaultName: String,
    files: List<SyncFileEntry>,
    busy: Boolean,
    onFullResync: () -> Unit
) {
    val counts = remember(files) { files.count { !it.deleted } to files.count { it.deleted } }
    SectionHeader(
        title = t("files_title"),
        subtitle = "$vaultName · " + t("files_n", counts.first) + " · " + t("trash_n", counts.second),
        action = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.xs)
            ) {
                TextButton(
                    onClick = onFullResync,
                    enabled = !busy
                ) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = AppTheme.colors.accent
                    )
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(
                        t("full_resync"),
                        style = MaterialTheme.typography.labelMedium,
                        color = AppTheme.colors.accent
                    )
                }
                StatusChip(
                    text = "${files.size}",
                    tone = Tone.Neutral,
                    leadingIcon = Icons.Rounded.Description
                )
            }
        }
    )
}

@Composable
private fun FileRow(entry: SyncFileEntry) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AppTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(MaterialTheme.shapes.small)
                .background(AppTheme.colors.surfaceAlt),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (entry.deleted) Icons.Rounded.History else Icons.Rounded.Description,
                contentDescription = null,
                tint = if (entry.deleted) AppTheme.colors.textFaint else AppTheme.colors.textDim,
                modifier = Modifier.size(16.dp)
            )
        }
        Spacer(Modifier.width(AppTheme.spacing.md))
        Column(Modifier.weight(1f)) {
            Text(
                entry.path,
                style = MaterialTheme.typography.bodyMedium,
                color = if (entry.deleted) AppTheme.colors.textDim else AppTheme.colors.textMain,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "rev ${entry.revision} · ${formatBytes(entry.sizeBytes)}",
                style = monoStyle(11.sp),
                color = AppTheme.colors.textFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(AppTheme.spacing.sm))
        StatusChip(
            text = if (entry.deleted) t("deleted") else t("synced"),
            tone = if (entry.deleted) Tone.Danger else Tone.Accent
        )
    }
}

/** One recycle-bin entry: decrypted path, deletion time/size, restore actions. */
@Composable
private fun TrashRow(
    entry: TrashEntry,
    busy: Boolean,
    onRestore: () -> Unit,
    onRenameRestore: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AppTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(MaterialTheme.shapes.small)
                .background(AppTheme.colors.surfaceAlt),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Rounded.History,
                contentDescription = null,
                tint = AppTheme.colors.textFaint,
                modifier = Modifier.size(16.dp)
            )
        }
        Spacer(Modifier.width(AppTheme.spacing.md))
        Column(Modifier.weight(1f)) {
            Text(
                entry.path ?: t("trash_path_undecryptable"),
                style = MaterialTheme.typography.bodyMedium,
                color = AppTheme.colors.textDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                t(
                    "trash_deleted_at",
                    relativeTime(entry.deletedAt),
                    formatBytes(entry.ciphertextBytes)
                ),
                style = monoStyle(11.sp),
                color = AppTheme.colors.textFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(AppTheme.spacing.sm))
        TextButton(onClick = onRenameRestore, enabled = !busy) {
            Text(t("trash_restore_rename"), style = MaterialTheme.typography.labelMedium)
        }
        OutlinedButton(
            onClick = onRestore,
            enabled = !busy,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.height(40.dp)
        ) {
            Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(AppTheme.spacing.xs))
            Text(t("trash_restore"), style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** `dir/name.txt` -> `dir/name (restored).txt`, a rename-restore starting point. */
private fun suggestedRestorePath(path: String): String {
    val dir = path.substringBeforeLast('/', missingDelimiterValue = "")
    val name = path.substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    val renamed = if (dot > 0) {
        name.substring(0, dot) + " (restored)" + name.substring(dot)
    } else {
        "$name (restored)"
    }
    return if (dir.isEmpty()) renamed else "$dir/$renamed"
}
