package com.rsync.app.ui.screens.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.LocalShowSnackbar
import com.rsync.app.plainTextClipEntry
import com.rsync.app.t
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.components.ConfirmDialog
import com.rsync.app.ui.components.EmptyStateView
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.components.UsageMeter
import com.rsync.app.ui.components.monoStyle
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.app.AppState
import com.rsync.shared.app.MainTab
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.SyncFileEntry
import com.rsync.shared.app.TrashEntry
import com.rsync.shared.platformName
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Realtime sync view: quota meter, open spaces with on/off switches, and the active vault's file
 * list, recycle bin, and live event stream as sections of one lazy list.
 */
@Composable
fun SyncScreen(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val showSnackbar = LocalShowSnackbar.current
    val syncTriggeredText = t("snackbar_sync_triggered")
    val syncPausedText = t("snackbar_sync_paused")
    val syncResumedText = t("snackbar_sync_resumed")
    val logsCopiedText = t("snackbar_logs_copied")
    val restoreStartedText = t("snackbar_trash_restore_started")
    val activeId = state.activeVaultId ?: state.selectedVault?.id
    val vault = state.selectedVault
    val vaultFiles = remember(state.files, activeId) { state.files.filter { it.vaultId == activeId } }
    var fileQuery by remember(activeId) { mutableStateOf("") }
    var fileFilter by remember(activeId) { mutableStateOf(FileStatusFilter.ALL) }
    var fileSort by remember(activeId) { mutableStateOf(FileSortOrder.NAME_ASC) }
    var selectedFile by remember(activeId) { mutableStateOf<SyncFileEntry?>(null) }
    var copiedLogs by remember { mutableStateOf(false) }
    LaunchedEffect(copiedLogs) {
        if (copiedLogs) {
            delay(1800L)
            copiedLogs = false
        }
    }
    val filteredFiles = remember(vaultFiles, fileQuery, fileFilter, fileSort) {
        filterAndSortSyncFiles(vaultFiles, fileQuery, fileFilter, fileSort)
    }
    var trashQuery by remember(activeId) { mutableStateOf("") }
    var trashSort by remember(activeId) { mutableStateOf(TrashSortOrder.DELETED_DESC) }
    val filteredTrash = remember(state.trashItems, trashQuery, trashSort) {
        filterAndSortTrashEntries(state.trashItems, trashQuery, trashSort)
    }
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

    selectedFile?.let { entry ->
        FileDetailDialog(
            entry = entry,
            onDismiss = { selectedFile = null }
        )
    }
    renameTarget?.let { target ->
        TrashRenameRestoreDialog(
            draft = renameDraft,
            onDraftChange = { renameDraft = it },
            busy = state.busy,
            onConfirm = {
                val vaultId = activeId
                val draft = renameDraft
                renameTarget = null
                if (vaultId != null) {
                    scope.launch {
                        controller.restoreTrashItem(vaultId, target.fileId, draft)
                    }
                }
            },
            onDismiss = { renameTarget = null }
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
            ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.elevatedCardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                )
            ) {
                Column(Modifier.padding(AppTheme.spacing.lg)) {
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
                SyncQuickActionsBar(
                    syncPaused = state.syncPaused,
                    onTogglePause = {
                        val nextPaused = !state.syncPaused
                        controller.setSyncPaused(nextPaused)
                        showSnackbar(if (nextPaused) syncPausedText else syncResumedText)
                    },
                    onSyncNow = {
                        controller.syncNow()
                        showSnackbar(syncTriggeredText)
                    }
                )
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
                    SkippedChangesBanner(
                        skippedCount = skippedCount,
                        enabled = !state.busy && !state.syncPaused,
                        onFullResync = {
                            scope.launch { controller.forceFullResync(vault.id) }
                        }
                    )
                }
            }
            if (vaultFiles.isNotEmpty()) {
                item(key = "files-filter") {
                    SyncFilesFilterBar(
                        query = fileQuery,
                        onQueryChange = { fileQuery = it },
                        filter = fileFilter,
                        onFilterChange = { fileFilter = it },
                        sortOrder = fileSort,
                        onSortOrderChange = { fileSort = it },
                        filteredCount = filteredFiles.size,
                        totalCount = vaultFiles.size
                    )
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
            } else if (filteredFiles.isEmpty()) {
                item(key = "files-filter-empty") {
                    EmptyStateView(
                        icon = Icons.Rounded.Search,
                        title = t("no_matching_files"),
                        message = fileQuery.ifBlank { t("empty_dir") },
                        actionLabel = t("reset_filter"),
                        onAction = {
                            fileQuery = ""
                            fileFilter = FileStatusFilter.ALL
                        }
                    )
                }
            } else {
                items(filteredFiles, key = { it.fileId }) { entry ->
                    FileRow(entry = entry, onClick = { selectedFile = entry })
                }
            }
            item(key = "trash-header") {
                SyncTrashHeader(
                    trashCount = if (state.trashVaultId == vault.id) state.trashItems.size else 0,
                    busy = state.busy,
                    canEmpty = state.trashVaultId == vault.id && state.trashItems.isNotEmpty(),
                    onRefresh = { scope.launch { controller.loadTrash(vault.id) } },
                    onRequestEmpty = { confirmEmptyTrash = true }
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
                            Text(t("trash_step_up_retry"), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            if (state.trashVaultId == vault.id && state.trashItems.size > 1) {
                item(key = "trash-filter") {
                    SyncTrashFilterBar(
                        query = trashQuery,
                        onQueryChange = { trashQuery = it },
                        sortOrder = trashSort,
                        onSortOrderChange = { trashSort = it },
                        filteredCount = filteredTrash.size,
                        totalCount = state.trashItems.size
                    )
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
            } else if (state.trashVaultId == vault.id && filteredTrash.isEmpty()) {
                item(key = "trash-filter-empty") {
                    EmptyStateView(
                        icon = Icons.Rounded.Search,
                        title = t("no_matching_trash"),
                        message = trashQuery.ifBlank { t("trash_empty_desc") },
                        actionLabel = t("reset_filter"),
                        onAction = { trashQuery = "" }
                    )
                }
            } else if (state.trashVaultId == vault.id) {
                items(filteredTrash, key = { "trash-" + it.fileId }) { entry ->
                    TrashRow(
                        entry = entry,
                        busy = state.busy,
                        onRestore = {
                            showSnackbar(restoreStartedText)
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
                SyncEventsHeader(
                    hasEvents = state.events.isNotEmpty(),
                    copiedLogs = copiedLogs,
                    onCopyLogs = {
                        scope.launch {
                            clipboard.setClipEntry(
                                plainTextClipEntry(
                                    "sync_events",
                                    state.events.take(40).joinToString("\n")
                                )
                            )
                            copiedLogs = true
                            showSnackbar(logsCopiedText)
                        }
                    }
                )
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
