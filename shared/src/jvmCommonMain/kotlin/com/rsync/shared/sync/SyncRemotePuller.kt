package com.rsync.shared.sync

import com.rsync.shared.db.SyncDao
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.protocol.ChangeItem
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates incremental remote changelog pulling and poison-change isolation
 * on behalf of [SyncEngine].
 */
internal class SyncRemotePuller(
    private val vaultId: String,
    private val api: ApiClient,
    private val dao: SyncDao,
    private val isVaultDeleted: () -> Boolean,
    private val clearPullPending: () -> Unit,
    private val incrementPullDepth: () -> Unit,
    private val decrementPullDepth: () -> Unit,
    private val isInFullResync: () -> Boolean,
    private val advanceCursorMonotonic: suspend (Long) -> Unit,
    private val applyRemoteChange: suspend (ChangeItem, String?) -> Unit,
    private val fullResync: suspend (String?, String) -> Unit,
    private val noteApiError: (Exception) -> Boolean,
    private val isTransient: (Exception) -> Boolean,
    private val skippedChanges: MutableList<String>,
    private val onEvent: (String) -> Unit
) {
    private val changeFailureCounts = ConcurrentHashMap<String, Int>()

    fun clearChangeFailures() {
        changeFailureCounts.clear()
    }

    suspend fun pullChanges(forceFileId: String?, allowResync: Boolean = true) {
        if (isVaultDeleted()) return
        clearPullPending()
        incrementPullDepth()
        try {
            var cursor = dao.cursorFor(vaultId)?.lastCursor ?: 0L
            var safety = 0
            while (safety++ < 1000) {
                val response = try {
                    api.changes(vaultId, cursor, 100)
                } catch (e: ApiException) {
                    if (e.code == "cursor_expired" && isInFullResync()) {
                        onEvent(
                            "pull_resync_deferred_during_full_resync:" +
                                "cursor_expired:cursor=$cursor"
                        )
                        return
                    }
                    if (allowResync && e.code == "cursor_expired") {
                        fullResync(forceFileId, "cursor_expired:cursor=$cursor")
                        return
                    }
                    throw e
                }
                if (response.latestCursor < cursor) {
                    if (isInFullResync()) {
                        onEvent(
                            "pull_resync_deferred_during_full_resync:" +
                                "cursor_ahead:cursor=$cursor" +
                                ":latest=${response.latestCursor}"
                        )
                        return
                    }
                    if (allowResync) {
                        fullResync(
                            forceFileId,
                            "cursor_ahead:cursor=$cursor:latest=${response.latestCursor}"
                        )
                        return
                    }
                    onEvent(
                        "pull_cursor_ahead_unresolved:cursor=$cursor" +
                            ":latest=${response.latestCursor}"
                    )
                    break
                }
                if (response.changes.isEmpty()) {
                    if (response.hasMore) {
                        onEvent(
                            "pull_empty_page_has_more:cursor=$cursor:latest=${response.latestCursor}"
                        )
                    } else if (response.latestCursor > cursor) {
                        cursor = response.latestCursor
                        advanceCursorMonotonic(cursor)
                    }
                    break
                }
                val pageStartCursor = cursor
                for (change in response.changes) {
                    applyWithPoisonPolicy(change) {
                        applyRemoteChange(change, forceFileId)
                    }
                    cursor = maxOf(cursor, change.cursor)
                    advanceCursorMonotonic(cursor)
                }
                if (!response.hasMore) {
                    if (response.latestCursor > cursor) {
                        cursor = response.latestCursor
                        advanceCursorMonotonic(cursor)
                    }
                    break
                }
                if (cursor <= pageStartCursor) {
                    onEvent("pull_no_progress:cursor=$cursor:latest=${response.latestCursor}")
                    break
                }
            }
        } finally {
            decrementPullDepth()
        }
    }

    suspend fun applyWithPoisonPolicy(
        change: ChangeItem,
        apply: suspend () -> Unit
    ) {
        val failureKey = "${change.cursor}:${change.fileId}"
        try {
            apply()
            changeFailureCounts.remove(failureKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (noteApiError(e)) throw e
            if (e is ApiException && (e.code == "rate_limited" || e.status == 429)) throw e
            val attempts = changeFailureCounts.merge(failureKey, 1, Int::plus) ?: 1
            if (isTransient(e) && attempts < MAX_CHANGE_ATTEMPTS) {
                onEvent(
                    "apply_failed_retry:cursor=${change.cursor}:fileId=${change.fileId}" +
                        ":attempt=$attempts:${e.message}"
                )
                throw e
            }
            changeFailureCounts.remove(failureKey)
            val record = "cursor=${change.cursor}:fileId=${change.fileId}" +
                ":attempts=$attempts:${e.message}"
            skippedChanges.add(record)
            onEvent("change_skipped:$record")
        }
    }

    companion object {
        const val MAX_CHANGE_ATTEMPTS = 3
    }
}
