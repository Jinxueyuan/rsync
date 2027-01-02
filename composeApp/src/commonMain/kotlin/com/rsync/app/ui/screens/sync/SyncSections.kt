package com.rsync.app.ui.screens.sync

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.rsync.app.t
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.components.AppTextField
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.theme.AppTheme

/** Dialog for restoring a deleted file under a new path when its original path is occupied. */
@Composable
internal fun TrashRenameRestoreDialog(
    draft: String,
    onDraftChange: (String) -> Unit,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("trash_restore_rename")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)) {
                Text(
                    t("trash_restore_rename_note"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AppTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    label = t("trash_new_path"),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !busy && draft.isNotBlank()
            ) { Text(t("trash_restore")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(t("cancel")) }
        }
    )
}

/** Pause/resume + sync-now global action bar for open vaults. */
@Composable
internal fun SyncQuickActionsBar(
    syncPaused: Boolean,
    onTogglePause: () -> Unit,
    onSyncNow: () -> Unit
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
        modifier = Modifier.fillMaxWidth()
    ) {
        FilledTonalButton(
            onClick = onTogglePause,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.weight(1f).height(44.dp)
        ) {
            Icon(
                if (syncPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(AppTheme.spacing.xs))
            Text(
                if (syncPaused) t("sync_resume") else t("sync_pause"),
                style = MaterialTheme.typography.labelMedium
            )
        }
        Button(
            onClick = onSyncNow,
            enabled = !syncPaused,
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

/** Warning banner shown when remote changes were skipped and a full resync is recommended. */
@Composable
internal fun SkippedChangesBanner(
    skippedCount: Int,
    enabled: Boolean,
    onFullResync: () -> Unit
) {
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
                onClick = onFullResync,
                enabled = enabled
            ) {
                Text(t("full_resync"), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** Search bar, status filter chips, sort selector, and live count for the active vault's files. */
@Composable
internal fun SyncFilesFilterBar(
    query: String,
    onQueryChange: (String) -> Unit,
    filter: FileStatusFilter,
    onFilterChange: (FileStatusFilter) -> Unit,
    sortOrder: FileSortOrder,
    onSortOrderChange: (FileSortOrder) -> Unit,
    filteredCount: Int,
    totalCount: Int
) {
    var sortMenuExpanded by remember { mutableStateOf(false) }
    val isFilterActive = query.isNotBlank() || filter != FileStatusFilter.ALL
    Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)) {
        AppTextField(
            value = query,
            onValueChange = onQueryChange,
            label = t("files_search_hint"),
            modifier = Modifier.fillMaxWidth(),
            leadingIcon = Icons.Rounded.Search,
            trailingIcon = if (query.isNotEmpty()) {
                {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = t("clear_search"),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            } else {
                null
            }
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val chips = listOf(
                FileStatusFilter.ALL to t("filter_all"),
                FileStatusFilter.SYNCED to t("filter_synced"),
                FileStatusFilter.DELETED to t("filter_deleted")
            )
            chips.forEach { (mode, label) ->
                FilterChip(
                    selected = filter == mode,
                    onClick = { onFilterChange(mode) },
                    label = { Text(label, style = MaterialTheme.typography.labelMedium) }
                )
            }
            Box {
                val sortOptions = listOf(
                    FileSortOrder.NAME_ASC to t("sort_name_asc"),
                    FileSortOrder.UPDATED_DESC to t("sort_updated_desc"),
                    FileSortOrder.SIZE_DESC to t("sort_size_desc"),
                    FileSortOrder.REVISION_DESC to t("sort_revision_desc")
                )
                val currentSortLabel = sortOptions.first { it.first == sortOrder }.second
                AssistChip(
                    onClick = { sortMenuExpanded = true },
                    label = { Text(currentSortLabel, style = MaterialTheme.typography.labelMedium) },
                    leadingIcon = {
                        Icon(
                            Icons.Rounded.SwapVert,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )
                DropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { sortMenuExpanded = false }
                ) {
                    sortOptions.forEach { (order, label) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            trailingIcon = if (sortOrder == order) {
                                {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                onSortOrderChange(order)
                                sortMenuExpanded = false
                            }
                        )
                    }
                }
            }
        }
        if (isFilterActive) {
            Text(
                t("files_showing_count", filteredCount, totalCount),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Header for the active vault's recycle bin with refresh and empty-trash actions. */
@Composable
internal fun SyncTrashHeader(
    trashCount: Int,
    busy: Boolean,
    canEmpty: Boolean,
    onRefresh: () -> Unit,
    onRequestEmpty: () -> Unit
) {
    SectionHeader(
        title = t("trash_title"),
        subtitle = t("trash_n", trashCount),
        action = {
            Row {
                TextButton(
                    onClick = onRefresh,
                    enabled = !busy
                ) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("trash_refresh"), style = MaterialTheme.typography.labelMedium)
                }
                TextButton(
                    onClick = onRequestEmpty,
                    enabled = !busy && canEmpty,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Icon(
                        Icons.Rounded.DeleteSweep,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("purge_deleted_only"), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    )
}

/** Header for the realtime events stream with one-tap copy-logs button. */
@Composable
internal fun SyncEventsHeader(
    hasEvents: Boolean,
    copiedLogs: Boolean,
    onCopyLogs: () -> Unit
) {
    SectionHeader(
        title = t("events_title"),
        action = if (hasEvents) {
            {
                TextButton(onClick = onCopyLogs) {
                    Icon(
                        if (copiedLogs) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(
                        if (copiedLogs) t("copied") else t("copy_logs"),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        } else {
            null
        }
    )
}

/** Search bar, sort selector, and live count for the active vault's recycle bin. */
@Composable
internal fun SyncTrashFilterBar(
    query: String,
    onQueryChange: (String) -> Unit,
    sortOrder: TrashSortOrder,
    onSortOrderChange: (TrashSortOrder) -> Unit,
    filteredCount: Int,
    totalCount: Int
) {
    var sortMenuExpanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)) {
        AppTextField(
            value = query,
            onValueChange = onQueryChange,
            label = t("trash_search_hint"),
            modifier = Modifier.fillMaxWidth(),
            leadingIcon = Icons.Rounded.Search,
            trailingIcon = if (query.isNotEmpty()) {
                {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = t("clear_search"),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            } else {
                null
            }
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box {
                val sortOptions = listOf(
                    TrashSortOrder.DELETED_DESC to t("trash_sort_deleted_desc"),
                    TrashSortOrder.NAME_ASC to t("sort_name_asc"),
                    TrashSortOrder.SIZE_DESC to t("sort_size_desc")
                )
                val currentSortLabel = sortOptions.first { it.first == sortOrder }.second
                AssistChip(
                    onClick = { sortMenuExpanded = true },
                    label = { Text(currentSortLabel, style = MaterialTheme.typography.labelMedium) },
                    leadingIcon = {
                        Icon(
                            Icons.Rounded.SwapVert,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )
                DropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { sortMenuExpanded = false }
                ) {
                    sortOptions.forEach { (order, label) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            trailingIcon = if (sortOrder == order) {
                                {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                onSortOrderChange(order)
                                sortMenuExpanded = false
                            }
                        )
                    }
                }
            }
            if (query.isNotBlank()) {
                Text(
                    t("trash_showing_count", filteredCount, totalCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
