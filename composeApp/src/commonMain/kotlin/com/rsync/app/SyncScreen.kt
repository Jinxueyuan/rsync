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
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.rsync.app.ui.AppTheme
import com.rsync.app.ui.EmptyStateView
import com.rsync.app.ui.SectionHeader
import com.rsync.app.ui.StatusChip
import com.rsync.app.ui.Tone
import com.rsync.app.ui.UsageMeter
import com.rsync.app.ui.formatBytes
import com.rsync.app.ui.monoStyle
import com.rsync.shared.app.AppState
import com.rsync.shared.app.MainTab
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.SyncFileEntry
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
    val usage = remember(state.vaults) {
        Triple(
            state.vaults.sumOf { it.currentBytes },
            state.vaults.sumOf { it.historyBytes },
            state.vaults.sumOf { it.reclaimingBytes }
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
                onToggle = { checked ->
                    if (checked) scope.launch { controller.retryVault(open.id) }
                    else controller.stopVault(open.id)
                },
                onSelect = { controller.setActiveVault(open.id) }
            )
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
                FilesHeader(vault.name, vaultFiles)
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
                        event,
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
 * One syncing space: name, on/off switch and a status strip along the bottom edge. Tapping the
 * card makes it the active space whose files and events are shown below.
 */
@Composable
private fun OpenVaultCard(
    name: String,
    statusRaw: String,
    active: Boolean,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
    onSelect: () -> Unit
) {
    val colors = AppTheme.colors
    val stopped = statusRaw == "stopped"
    val tone = statusTone(statusRaw)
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
                        statusLabel(statusRaw),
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
        "preparing" -> t("status_preparing")
        "ws" -> when (tail) {
            "connecting" -> t("status_connecting")
            "connected" -> t("status_connected")
            "synced" -> t("status_synced")
            else -> raw
        }
        "started" -> t("status_started")
        "uploaded" -> t("status_uploaded", tail)
        "downloaded" -> t("status_downloaded", tail)
        "deleted" -> t("status_deleted", tail)
        "merged" -> t("status_merged", tail)
        "conflict" -> t("status_conflict", tail)
        "delete_conflict" -> t("status_delete_conflict", tail)
        "scan_delete_aborted" -> t("status_scan_delete_aborted")
        "root_missing" -> t("status_root_missing")
        "root_unreadable" -> t("status_root_unreadable")
        else -> if (head.endsWith("_failed")) t("status_failed", tail) else raw
    }
}

@Composable
private fun FilesHeader(vaultName: String, files: List<SyncFileEntry>) {
    val counts = remember(files) { files.count { !it.deleted } to files.count { it.deleted } }
    SectionHeader(
        title = t("files_title"),
        subtitle = "$vaultName · " + t("files_n", counts.first) + " · " + t("trash_n", counts.second),
        action = {
            StatusChip(
                text = "${files.size}",
                tone = Tone.Neutral,
                leadingIcon = Icons.Rounded.Description
            )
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
