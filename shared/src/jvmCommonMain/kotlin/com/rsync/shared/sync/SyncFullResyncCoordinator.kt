package com.rsync.shared.sync

import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.SyncDao
import com.rsync.shared.db.VaultCursor
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.nowMillis
import com.rsync.shared.protocol.ChangeItem
import com.rsync.shared.protocol.SnapshotFileItem
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * Coordinates snapshot-based and changelog-replay full resyncs for
 * [SyncEngine]. Always invoked under the engine's `syncMutex` with
 * `fullResyncDepth > 0`.
 */
internal class SyncFullResyncCoordinator(
    private val vaultId: String,
    private val api: ApiClient,
    private val dao: SyncDao,
    private val fileFor: (String) -> File,
    private val suppress: (String) -> Unit,
    private val isLocalDirty: (LocalSyncState, File) -> Boolean,
    private val snapshotLocalFile: (File) -> File,
    private val saveConflictCopyFromFile: suspend (normalizedPath: String, source: File) -> String,
    private val applyWithPoisonPolicy: suspend (ChangeItem, suspend () -> Unit) -> Unit,
    private val applyRemoteChange: suspend (ChangeItem, forceFileId: String?) -> Unit,
    private val advanceCursorMonotonic: suspend (Long) -> Unit,
    private val pullCatchup: suspend (forceFileId: String?) -> Unit,
    private val clearChangeFailures: () -> Unit,
    private val noteApiError: (Exception) -> Boolean,
    private val onEvent: (String) -> Unit
) {
    suspend fun run(forceFileId: String?, reason: String) {
        onEvent("full_resync_started:$reason")
        val collected = try {
            SyncSnapshotCollector.collect(api, vaultId) { fileCount, cursor, pages ->
                onEvent(
                    "full_resync_snapshot_collected:files=$fileCount" +
                        ":snapshot_cursor=$cursor:pages=$pages"
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if ((e.status == 404 || e.status == 405) &&
                e.code != "vault_deleted" && e.code != "session_revoked"
            ) {
                onEvent(
                    "full_resync_snapshot_unavailable:status=${e.status}:code=${e.code}"
                )
                null
            } else {
                noteApiError(e)
                onEvent(
                    "full_resync_snapshot_failed:status=${e.status}:code=${e.code}"
                )
                throw e
            }
        } catch (e: Exception) {
            onEvent("full_resync_snapshot_failed:${e.message}")
            throw e
        }
        if (collected == null) {
            fullResyncReplay(forceFileId)
            return
        }
        applySnapshotResync(forceFileId, collected.first, collected.second)
    }

    private suspend fun applySnapshotResync(
        forceFileId: String?,
        snapshotCursor: Long,
        items: List<SnapshotFileItem>
    ) {
        val preExistingIds = dao.stateSummariesForVault(vaultId)
            .map { it.fileId }.toSet()
        val snapshotIds = items.map { it.fileId }.toSet()
        for (item in items) {
            val change = ChangeItem(
                cursor = 0L,
                op = "upsert",
                fileId = item.fileId,
                versionId = item.versionId,
                revision = item.revision,
                encryptedPath = item.encryptedPath,
                pathHash = item.pathHash,
                encryptedMeta = item.encryptedMeta,
                ciphertextBytes = item.ciphertextBytes,
                chunks = item.chunks,
                deletedAt = null,
                updatedAt = item.updatedAt
            )
            applyWithPoisonPolicy(change) {
                applyResyncChange(change, forceFileId)
            }
        }
        val (absentDeleted, absentDirtyPreserved) =
            reconcileAbsentAfterSnapshot(
                preExistingIds, snapshotIds, forceFileId,
                snapshotEmpty = items.isEmpty()
            )
        dao.upsertCursor(VaultCursor(vaultId, snapshotCursor, nowMillis()))
        onEvent(
            "full_resync_snapshot_applied:files=${items.size}" +
                ":absent_deleted=$absentDeleted" +
                ":absent_dirty_preserved=$absentDirtyPreserved" +
                ":snapshot_cursor=$snapshotCursor"
        )
        pullCatchup(forceFileId)
        onEvent(
            "full_resync_snapshot_completed:files=${items.size}" +
                ":snapshot_cursor=$snapshotCursor"
        )
    }

    private suspend fun reconcileAbsentAfterSnapshot(
        preExistingIds: Set<String>,
        snapshotIds: Set<String>,
        forceFileId: String?,
        snapshotEmpty: Boolean
    ): Pair<Int, Int> {
        val candidates = dao.stateSummariesForVault(vaultId).filter {
            !it.isDeleted && it.fileId in preExistingIds && it.fileId !in snapshotIds
        }
        if (candidates.isEmpty()) return 0 to 0
        if (snapshotEmpty &&
            candidates.size > SNAPSHOT_EMPTY_ABSENT_GUARD_THRESHOLD
        ) {
            onEvent(
                "full_resync_snapshot_mass_delete_guard:absent=${candidates.size}" +
                    ":threshold=$SNAPSHOT_EMPTY_ABSENT_GUARD_THRESHOLD" +
                    ":kept=${candidates.size}"
            )
            return 0 to 0
        }
        var deleted = 0
        var dirtyPreserved = 0
        for (summary in candidates) {
            val state = dao.stateFor(summary.fileId) ?: continue
            if (state.isDeleted) continue
            try {
                val file = fileFor(state.path)
                when {
                    state.fileId == forceFileId ->
                        onEvent(
                            "full_resync_snapshot_absent_force_kept:${state.path}"
                        )
                    file.exists() && !file.isFile ->
                        onEvent(
                            "full_resync_snapshot_absent_nonregular_kept:${state.path}"
                        )
                    isLocalDirty(state, file) -> {
                        val snapshot = snapshotLocalFile(file)
                        val conflictPath = try {
                            saveConflictCopyFromFile(state.path, snapshot)
                        } finally {
                            snapshot.delete()
                        }
                        suppress(state.path)
                        file.delete()
                        if (file.exists()) {
                            throw IllegalStateException(
                                "could not delete absent dirty file ${state.path}"
                            )
                        }
                        tombstoneAbsentAfterSnapshot(state)
                        dirtyPreserved++
                        onEvent(
                            "full_resync_snapshot_absent_dirty_preserved:" +
                                "${state.path} -> $conflictPath"
                        )
                    }
                    else -> {
                        if (file.isFile) {
                            suppress(state.path)
                            file.delete()
                            if (file.exists()) {
                                throw IllegalStateException(
                                    "could not delete absent clean file ${state.path}"
                                )
                            }
                        }
                        tombstoneAbsentAfterSnapshot(state)
                        deleted++
                        onEvent(
                            "full_resync_snapshot_absent_deleted:${state.path}"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) throw e
                onEvent(
                    "full_resync_snapshot_absent_failed:${state.path}:${e.message}"
                )
            }
        }
        return deleted to dirtyPreserved
    }

    private suspend fun tombstoneAbsentAfterSnapshot(state: LocalSyncState) {
        dao.upsertState(
            state.copy(
                isDeleted = true,
                versionId = "",
                baseContentEncrypted = null,
                localMtimeMs = 0,
                localSizeBytes = 0,
                updatedAt = nowMillis()
            )
        )
    }

    private suspend fun fullResyncReplay(forceFileId: String?) {
        val latestByFile = linkedMapOf<String, ChangeItem>()
        var cursor = 0L
        var latestCursor = 0L
        var safety = 0
        while (safety++ < 10_000) {
            val response = try {
                api.changes(vaultId, cursor, 100)
            } catch (e: ApiException) {
                if (e.code == "cursor_expired") {
                    onEvent("full_resync_failed:cursor_expired_at:$cursor")
                }
                throw e
            }
            latestCursor = maxOf(latestCursor, response.latestCursor)
            if (response.changes.isEmpty()) {
                if (response.hasMore) {
                    onEvent(
                        "full_resync_failed:empty_page_has_more:cursor=$cursor" +
                            ":latest=${response.latestCursor}"
                    )
                    throw IllegalStateException(
                        "full resync: empty page with has_more at cursor $cursor"
                    )
                }
                break
            }
            val pageStartCursor = cursor
            for (change in response.changes) {
                val previous = latestByFile[change.fileId]
                if (previous == null || change.cursor >= previous.cursor) {
                    latestByFile[change.fileId] = change
                }
                cursor = maxOf(cursor, change.cursor)
            }
            if (!response.hasMore) break
            if (cursor <= pageStartCursor) {
                onEvent("full_resync_failed:no_progress:cursor=$cursor")
                throw IllegalStateException("full resync: no progress at cursor $cursor")
            }
        }
        dao.upsertCursor(VaultCursor(vaultId, 0L, nowMillis()))
        clearChangeFailures()
        val ordered = latestByFile.values.sortedBy { it.cursor }
        for (change in ordered) {
            applyWithPoisonPolicy(change) {
                applyResyncChange(change, forceFileId)
            }
            advanceCursorMonotonic(change.cursor)
        }
        if (latestCursor > 0L) advanceCursorMonotonic(latestCursor)
        reconcileAbsentAfterResync(latestByFile.keys)
        onEvent(
            "full_resync_completed:files=${ordered.size}:latest_cursor=$latestCursor"
        )
    }

    private suspend fun applyResyncChange(change: ChangeItem, forceFileId: String?) {
        val existing = dao.stateFor(change.fileId)
        if (existing != null && existing.isDeleted &&
            change.op != "delete" && change.deletedAt == null &&
            existing.revision > change.revision
        ) {
            onEvent(
                "full_resync_local_delete_ahead:${existing.path}" +
                    ":local_revision=${existing.revision}" +
                    ":remote_revision=${change.revision}"
            )
            return
        }
        var aheadSnapshot: File? = null
        var aheadPath: String? = null
        if (existing != null && !existing.isDeleted &&
            forceFileId != change.fileId &&
            existing.versionId.isNotEmpty() &&
            existing.versionId != change.versionId &&
            existing.revision >= change.revision
        ) {
            val file = fileFor(existing.path)
            if (file.isFile && !isLocalDirty(existing, file)) {
                aheadSnapshot = snapshotLocalFile(file)
                aheadPath = existing.path
            }
        }
        try {
            applyRemoteChange(change, forceFileId)
            if (aheadSnapshot != null && aheadPath != null) {
                val refreshed = dao.stateFor(change.fileId)
                val remoteHash = refreshed?.takeIf { !it.isDeleted }?.wholePlainSha256
                if (SyncFileIo.sha256HexStreaming(aheadSnapshot) != remoteHash) {
                    onEvent("full_resync_local_ahead_preserved:$aheadPath")
                    saveConflictCopyFromFile(aheadPath, aheadSnapshot)
                }
            }
        } finally {
            aheadSnapshot?.delete()
        }
    }

    private suspend fun reconcileAbsentAfterResync(remoteFileIds: Set<String>) {
        val absent = dao.stateSummariesForVault(vaultId)
            .filter { !it.isDeleted && it.fileId !in remoteFileIds }
        if (absent.isEmpty()) return
        var dirty = 0
        for (summary in absent) {
            val state = dao.stateFor(summary.fileId) ?: continue
            val file = fileFor(state.path)
            if (file.isFile && isLocalDirty(state, file)) {
                dirty++
                onEvent("full_resync_local_unsynced_preserved:${state.path}")
            }
        }
        onEvent("full_resync_local_absent_kept:count=${absent.size}:dirty=$dirty")
    }

    companion object {
        const val SNAPSHOT_EMPTY_ABSENT_GUARD_THRESHOLD = 10
    }
}
