package com.rsync.app.ui.screens.sync

import androidx.compose.runtime.Composable
import com.rsync.app.L10n
import com.rsync.app.LocalLang
import com.rsync.app.ui.components.Tone
import com.rsync.shared.app.SyncFileEntry
import com.rsync.shared.app.TrashEntry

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
