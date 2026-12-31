package com.rsync.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.AppCard
import com.rsync.app.ui.AppTheme
import com.rsync.app.ui.AppTextField
import com.rsync.app.ui.EmptyStateView
import com.rsync.app.ui.SectionHeader
import com.rsync.app.ui.StatusChip
import com.rsync.app.ui.Tone
import com.rsync.app.ui.UsageMeter
import com.rsync.app.ui.formatBytes
import com.rsync.app.ui.monoStyle
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.SyncFileEntry
import kotlinx.coroutines.launch

/**
 * Realtime sync view: quota meter, open spaces with on/off switches, active vault detail with a
 * file list and the live event stream. Wide windows place files and events side by side.
 */
@Composable
fun SyncScreen(controller: RsyncController, state: AppState, onOpenSpaces: () -> Unit) {
    val scope = rememberCoroutineScope()
    val activeId = state.activeVaultId ?: state.selectedVault?.id
    val vault = state.selectedVault
    val activeStatus = activeId?.let { state.syncStatuses[it] } ?: state.syncStatus
    val vaultFiles = state.files.filter { it.vaultId == activeId }
    var folder by remember(state.activeVaultId, state.folderPath) { mutableStateOf(state.folderPath) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)
    ) {
        AppCard {
            SectionHeader(title = t("total_capacity"))
            Spacer(Modifier.height(AppTheme.spacing.md))
            UsageMeter(
                usedBytes = state.totalUsedBytes,
                quotaBytes = state.quotaBytes,
                currentBytes = state.vaults.sumOf { it.currentBytes },
                historyBytes = state.vaults.sumOf { it.historyBytes },
                reclaimingBytes = state.vaults.sumOf { it.reclaimingBytes },
                labels = Triple(t("current"), t("history"), t("reclaiming"))
            )
        }

        AppCard {
            SectionHeader(
                title = t("syncing_spaces"),
                subtitle = if (state.openVaults.isEmpty()) t("no_syncing") else null
            )
            state.openVaults.forEach { open ->
                val status = state.syncStatuses[open.id] ?: ""
                val stopped = status == "stopped"
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = AppTheme.spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            open.name,
                            style = MaterialTheme.typography.titleSmall,
                            color = AppTheme.colors.textMain,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            if (stopped) t("sync_off") else statusLabel(status),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (stopped) AppTheme.colors.textDim else AppTheme.colors.accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(
                        checked = !stopped,
                        onCheckedChange = { checked ->
                            if (checked) scope.launch { controller.retryVault(open.id) }
                            else controller.stopVault(open.id)
                        },
                        enabled = !state.busy,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = AppTheme.colors.accent,
                            checkedThumbColor = AppTheme.colors.onAccent,
                            uncheckedTrackColor = AppTheme.colors.surfaceAlt,
                            uncheckedThumbColor = AppTheme.colors.textDim,
                            uncheckedBorderColor = AppTheme.colors.borderStrong
                        )
                    )
                }
            }
        }

        if (activeId == null || vault == null) {
            AppCard {
                EmptyStateView(
                    icon = Icons.Rounded.CloudOff,
                    title = t("no_active_vault_title"),
                    message = t("no_active_vault_desc"),
                    actionLabel = t("open_a_space"),
                    onAction = onOpenSpaces
                )
            }
            return@Column
        }

        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        vault.name,
                        style = MaterialTheme.typography.headlineSmall,
                        color = AppTheme.colors.textMain,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(AppTheme.spacing.xs))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusChip(
                            text = statusLabel(activeStatus),
                            tone = if (activeStatus == "stopped") Tone.Neutral else Tone.Accent,
                            leadingIcon = if (activeStatus == "stopped") Icons.Rounded.CloudOff else Icons.Rounded.CloudSync
                        )
                        Spacer(Modifier.width(AppTheme.spacing.sm))
                        Text(
                            state.deviceId,
                            style = monoStyle(11.sp),
                            color = AppTheme.colors.textFaint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                OutlinedButton(
                    onClick = { controller.stopVault(activeId) },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.height(40.dp)
                ) {
                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("stop"), style = MaterialTheme.typography.labelMedium)
                }
                Spacer(Modifier.width(AppTheme.spacing.sm))
                Button(
                    onClick = { scope.launch { controller.retryVault(activeId) } },
                    enabled = !state.busy,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.height(40.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AppTheme.colors.accent,
                        contentColor = AppTheme.colors.onAccent
                    )
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("resync"), style = MaterialTheme.typography.labelMedium)
                }
            }
            Spacer(Modifier.height(AppTheme.spacing.lg))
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
                OutlinedButton(
                    onClick = { scope.launch { controller.changeFolder(activeId, folder) } },
                    enabled = !state.busy,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.height(48.dp)
                ) {
                    Text(t("change_dir"), style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 760.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)) {
                    FilesCard(vaultFiles, Modifier.weight(2f))
                    EventsCard(state, Modifier.weight(1f))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)) {
                    FilesCard(vaultFiles, Modifier.fillMaxWidth())
                    EventsCard(state, Modifier.fillMaxWidth())
                }
            }
        }
    }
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
        else -> if (head.endsWith("_failed")) t("status_failed", tail) else raw
    }
}

@Composable
private fun FilesCard(files: List<SyncFileEntry>, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier, contentPadding = PaddingValues(AppTheme.spacing.lg)) {
        SectionHeader(
            title = t("files_title"),
            subtitle = t("files_n", files.count { !it.deleted }) + " · " + t("trash_n", files.count { it.deleted }),
            action = {
                StatusChip(
                    text = "${files.size}",
                    tone = Tone.Neutral,
                    leadingIcon = Icons.Rounded.Description
                )
            }
        )
        Spacer(Modifier.height(AppTheme.spacing.md))
        if (files.isEmpty()) {
            EmptyStateView(
                icon = Icons.Rounded.FolderOpen,
                title = t("no_files_title"),
                message = t("empty_dir")
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                items(files, key = { it.fileId }) { entry ->
                    FileRow(entry)
                }
            }
        }
    }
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

@Composable
private fun EventsCard(state: AppState, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier, contentPadding = PaddingValues(AppTheme.spacing.lg)) {
        SectionHeader(title = t("events_title"))
        Spacer(Modifier.height(AppTheme.spacing.md))
        if (state.events.isEmpty()) {
            EmptyStateView(
                icon = Icons.Rounded.CloudSync,
                title = t("no_events_title"),
                message = t("waiting_events")
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                items(state.events.take(40)) { event ->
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
