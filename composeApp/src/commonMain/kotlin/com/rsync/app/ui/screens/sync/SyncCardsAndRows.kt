package com.rsync.app.ui.screens.sync

import com.rsync.app.L10n
import com.rsync.app.LocalLang
import com.rsync.app.t
import com.rsync.app.SafFolderPickerButton
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.components.StatusChip
import com.rsync.app.ui.components.Tone
import com.rsync.app.ui.components.formatBytes
import com.rsync.app.ui.components.monoStyle
import com.rsync.app.ui.components.relativeTime
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.app.SyncFileEntry
import com.rsync.shared.app.TrashEntry

/**
 * Android SAF folder binding for the active space: shows the bound
 * tree URI (or that none is bound), the picker, and unbind. Files are
 * kept on both sides when unbinding — only the bridge stops.
 */
@Composable
internal fun SafFolderCard(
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
            color = if (safUri != null) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(AppTheme.spacing.xs))
        Text(
            t("saf_folder_note"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(AppTheme.spacing.md))
        Row(
            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SafFolderPickerButton(enabled = !busy, onPicked = onPicked)
            if (safUri != null) {
                TextButton(
                    onClick = onClear,
                    enabled = !busy,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(t("saf_folder_clear"), style = MaterialTheme.typography.labelMedium)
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
internal fun OpenVaultCard(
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
        Tone.Accent, Tone.Success -> MaterialTheme.colorScheme.primary
        Tone.Warn -> colors.warn
        Tone.Danger -> MaterialTheme.colorScheme.error
        Tone.Info -> MaterialTheme.colorScheme.tertiary
        Tone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val toneContainer = when (tone) {
        Tone.Accent, Tone.Success -> MaterialTheme.colorScheme.primaryContainer
        Tone.Warn -> colors.warnSoft
        Tone.Danger -> MaterialTheme.colorScheme.errorContainer
        Tone.Info -> MaterialTheme.colorScheme.tertiaryContainer
        Tone.Neutral -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    AppCard(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = active, enabled = !busy, role = Role.Tab) { onSelect() }
            .semantics { this.selected = active },
        contentPadding = PaddingValues(
            start = AppTheme.spacing.lg,
            end = AppTheme.spacing.md,
            top = AppTheme.spacing.md,
            bottom = AppTheme.spacing.md
        ),
        borderColor = if (active) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.outlineVariant
        },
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
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Switch(
                checked = !stopped,
                onCheckedChange = onToggle,
                enabled = !busy
            )
        }
    }
}

/** Color tone for a raw engine status. */
internal fun statusTone(raw: String): Tone = when {
    raw.isBlank() || raw == "stopped" -> Tone.Neutral
    raw.contains("failed") || raw.startsWith("conflict") || raw.startsWith("delete_conflict") ||
        raw.startsWith("scan_delete_aborted") || raw.startsWith("root_missing") ||
        raw.startsWith("root_unreadable") -> Tone.Danger
    raw == "preparing" || raw == "ws:connecting" -> Tone.Warn
    else -> Tone.Accent
}

/**
 * Pure mapper from raw engine status strings (for example `ws:synced` or `uploaded:notes.txt`)
 * to localized labels, falling back to the raw value for anything unknown.
 */
internal fun formatStatusLabel(raw: String, lang: String): String {
    if (raw.isBlank()) return L10n.tr(lang, "sync_status_idle")
    val head = raw.substringBefore(':')
    val tail = raw.substringAfter(':', missingDelimiterValue = "")
    return when (head) {
        "stopped" -> L10n.tr(lang, "sync_off")
        "paused" -> L10n.tr(lang, "sync_paused")
        "sync_now" -> L10n.tr(lang, "status_sync_now")
        "preparing" -> L10n.tr(lang, "status_preparing")
        "ws" -> when (tail) {
            "connecting" -> L10n.tr(lang, "status_connecting")
            "connected" -> L10n.tr(lang, "status_connected")
            "synced" -> L10n.tr(lang, "status_synced")
            else -> raw
        }
        "started" -> L10n.tr(lang, "status_started")
        "already_started" -> L10n.tr(lang, "status_already_started")
        "uploaded" -> L10n.tr(lang, "status_uploaded", tail)
        "downloaded" -> L10n.tr(lang, "status_downloaded", tail)
        "deleted" -> L10n.tr(lang, "status_deleted", tail)
        "renamed" -> L10n.tr(lang, "status_renamed", tail)
        "merged" -> L10n.tr(lang, "status_merged", tail)
        "conflict" -> L10n.tr(lang, "status_conflict", tail)
        "delete_conflict" -> L10n.tr(lang, "status_delete_conflict", tail)
        "scan_delete_aborted" -> L10n.tr(lang, "status_scan_delete_aborted")
        "root_missing" -> L10n.tr(lang, "status_root_missing")
        "root_unreadable" -> L10n.tr(lang, "status_root_unreadable")
        "saf_synced" -> L10n.tr(lang, "status_saf_synced", tail)
        "saf_conflict" -> L10n.tr(lang, "status_saf_conflict", tail)
        "saf_permission_lost" -> L10n.tr(lang, "status_saf_permission_lost")
        "saf_unavailable" -> L10n.tr(lang, "status_saf_unavailable")
        "saf_mass_delete_guard" -> L10n.tr(lang, "status_saf_mass_delete_guard")
        "quota_exceeded" -> L10n.tr(lang, "status_quota_exceeded")
        "rate_limited" -> L10n.tr(lang, "status_rate_limited")
        "upload_paused" -> L10n.tr(lang, "status_upload_paused", tail)
        "delete_paused" -> L10n.tr(lang, "status_delete_paused", tail)
        "full_resync_started" -> L10n.tr(lang, "status_full_resync")
        "session_revoked" -> L10n.tr(lang, "status_session_revoked")
        "vault_deleted" -> L10n.tr(lang, "status_vault_deleted")
        "symlink_skipped" -> L10n.tr(lang, "status_symlink_skipped", tail)
        "path_normalized" -> L10n.tr(lang, "status_path_normalized", tail)
        "change_skipped" -> L10n.tr(lang, "status_change_skipped")
        "missing_blobs_repair" -> L10n.tr(lang, "status_missing_blobs_repair", tail)
        "path_collision", "path_case_collision" -> L10n.tr(lang, "status_path_collision", tail)
        else -> when {
            // Transport failures arrive as *_failed:<localized message>
            // (older builds embedded raw Ktor text); never show either
            // verbatim — map to a localized, actionable label.
            raw.contains("网络连接超时") || raw.contains("Socket timeout") ||
                raw.contains("network_timeout") ->
                L10n.tr(lang, "status_failed", L10n.tr(lang, "status_network_timeout"))
            raw.contains("网络连接失败") || raw.contains("network_error") ->
                L10n.tr(lang, "status_failed", L10n.tr(lang, "status_network_error"))
            head.endsWith("_failed") -> L10n.tr(lang, "status_generic_failed")
            else -> raw
        }
    }
}

@Composable
internal fun statusLabel(raw: String): String = formatStatusLabel(raw, LocalLang.current)

/**
 * Pure localizer for one realtime-event line (`[vault name] raw-event`): keeps the vault name
 * verbatim, routes the event through [formatStatusLabel], and degrades unknown lines safely.
 */
internal fun formatEventLabel(raw: String, lang: String): String {
    if (!raw.startsWith("[")) return formatStatusLabel(raw, lang)
    val close = raw.indexOf("] ")
    if (close < 0) return raw
    val vaultName = raw.substring(1, close)
    val event = raw.substring(close + 2)
    return "[$vaultName] " + formatStatusLabel(event, lang)
}

@Composable
internal fun eventLabel(raw: String): String = formatEventLabel(raw, LocalLang.current)

@Composable
internal fun FilesHeader(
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
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("full_resync"), style = MaterialTheme.typography.labelMedium)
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
internal fun FileRow(
    entry: SyncFileEntry,
    onClick: (() -> Unit)? = null
) {
    Column {
        ListItem(
            modifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier,
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = {
                Surface(
                    modifier = Modifier.size(36.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (entry.deleted) Icons.Rounded.History else Icons.Rounded.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            },
            headlineContent = {
                Text(
                    entry.path,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (entry.deleted) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            supportingContent = {
                val updatedLabel = entry.updatedAt.takeIf { it > 0L }?.let { " · ${relativeTime(it)}" }.orEmpty()
                Text(
                    "rev ${entry.revision} · ${formatBytes(entry.sizeBytes)}$updatedLabel",
                    style = monoStyle(11.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            trailingContent = {
                StatusChip(
                    text = if (entry.deleted) t("deleted") else t("synced"),
                    tone = if (entry.deleted) Tone.Danger else Tone.Accent
                )
            }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

/** One recycle-bin entry: decrypted path, deletion time/size, restore actions. */
@Composable
internal fun TrashRow(
    entry: TrashEntry,
    busy: Boolean,
    onRestore: () -> Unit,
    onRenameRestore: () -> Unit
) {
    Column {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = {
                Surface(
                    modifier = Modifier.size(36.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Rounded.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            },
            headlineContent = {
                Text(
                    entry.path ?: t("trash_path_undecryptable"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            supportingContent = {
                Text(
                    t(
                        "trash_deleted_at",
                        relativeTime(entry.deletedAt),
                        formatBytes(entry.ciphertextBytes)
                    ),
                    style = monoStyle(11.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.xs)
                ) {
                    TextButton(onClick = onRenameRestore, enabled = !busy) {
                        Text(t("trash_restore_rename"), style = MaterialTheme.typography.labelMedium)
                    }
                    FilledTonalButton(
                        onClick = onRestore,
                        enabled = !busy,
                        shape = MaterialTheme.shapes.small,
                        contentPadding = PaddingValues(horizontal = AppTheme.spacing.md, vertical = AppTheme.spacing.xs),
                        modifier = Modifier.height(36.dp)
                    ) {
                        Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(AppTheme.spacing.xs))
                        Text(t("trash_restore"), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

/** `dir/name.txt` -> `dir/name (restored).txt`, a rename-restore starting point. */
internal fun suggestedRestorePath(path: String): String {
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

/** Filter tabs for the active vault's file list. */
internal enum class FileStatusFilter { ALL, SYNCED, DELETED }

/** Filters [files] by status and case-insensitive path substring [query]. */
internal fun filterSyncFiles(
    files: List<SyncFileEntry>,
    query: String,
    filter: FileStatusFilter
): List<SyncFileEntry> {
    val needle = query.trim()
    return files.filter { entry ->
        val matchesStatus = when (filter) {
            FileStatusFilter.ALL -> true
            FileStatusFilter.SYNCED -> !entry.deleted
            FileStatusFilter.DELETED -> entry.deleted
        }
        matchesStatus && (needle.isEmpty() || entry.path.contains(needle, ignoreCase = true))
    }
}

/** Sort orders for the active vault's file list. */
internal enum class FileSortOrder { NAME_ASC, UPDATED_DESC, SIZE_DESC, REVISION_DESC }

/** Sorts [files] according to [sortOrder], breaking ties by case-insensitive path. */
internal fun sortSyncFiles(
    files: List<SyncFileEntry>,
    sortOrder: FileSortOrder
): List<SyncFileEntry> = when (sortOrder) {
    FileSortOrder.NAME_ASC -> files.sortedBy { it.path.lowercase() }
    FileSortOrder.UPDATED_DESC -> files.sortedWith(
        compareByDescending<SyncFileEntry> { it.updatedAt }.thenBy { it.path.lowercase() }
    )
    FileSortOrder.SIZE_DESC -> files.sortedWith(
        compareByDescending<SyncFileEntry> { it.sizeBytes }.thenBy { it.path.lowercase() }
    )
    FileSortOrder.REVISION_DESC -> files.sortedWith(
        compareByDescending<SyncFileEntry> { it.revision }.thenBy { it.path.lowercase() }
    )
}

/** Filters and sorts [files] by status, path query, and [sortOrder]. */
internal fun filterAndSortSyncFiles(
    files: List<SyncFileEntry>,
    query: String,
    filter: FileStatusFilter,
    sortOrder: FileSortOrder
): List<SyncFileEntry> = sortSyncFiles(filterSyncFiles(files, query, filter), sortOrder)

/** Sort orders for the active vault's recycle bin. */
internal enum class TrashSortOrder { DELETED_DESC, NAME_ASC, SIZE_DESC }

/** Filters [entries] by case-insensitive path substring and sorts according to [sortOrder]. */
internal fun filterAndSortTrashEntries(
    entries: List<TrashEntry>,
    query: String,
    sortOrder: TrashSortOrder
): List<TrashEntry> {
    val needle = query.trim()
    val filtered = if (needle.isEmpty()) {
        entries
    } else {
        entries.filter { entry ->
            entry.path?.contains(needle, ignoreCase = true) == true
        }
    }
    val keyOf: (TrashEntry) -> String = { (it.path ?: it.fileId).lowercase() }
    return when (sortOrder) {
        TrashSortOrder.DELETED_DESC -> filtered.sortedWith(
            compareByDescending<TrashEntry> { it.deletedAt }.thenBy(keyOf)
        )
        TrashSortOrder.NAME_ASC -> filtered.sortedBy(keyOf)
        TrashSortOrder.SIZE_DESC -> filtered.sortedWith(
            compareByDescending<TrashEntry> { it.ciphertextBytes }.thenBy(keyOf)
        )
    }
}
