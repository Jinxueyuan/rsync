package com.rsync.shared.sync

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.SyncDao
import kotlinx.coroutines.CancellationException
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Encapsulates conflict resolution, three-way UTF-8 text merging, and
 * conflict-copy materialization for [SyncEngine]. Always invoked under
 * the engine's `syncMutex`.
 */
internal class SyncConflictResolver(
    private val vaultId: String,
    private val deviceId: String,
    private val contentKey: ByteArray,
    private val dao: SyncDao,
    private val fileFor: (String) -> File,
    private val suppress: (String) -> Unit,
    private val writeAtomic: (normalizedPath: String, target: File, bytes: ByteArray) -> Unit,
    private val writeAtomicFromFile: (normalizedPath: String, target: File, source: File, moveSource: Boolean) -> Unit,
    private val pullChanges: suspend (forceFileId: String?) -> Unit,
    private val upsertLocal: suspend (path: String, forceReencrypt: Boolean) -> Unit,
    private val onEvent: (String) -> Unit
) {
    /** Saves [content] as a conflict copy next to [normalizedPath] and uploads it as a new file. */
    suspend fun saveConflictCopy(normalizedPath: String, content: ByteArray): String {
        val conflictPath = uniqueConflictPath(normalizedPath)
        writeAtomic(conflictPath, fileFor(conflictPath), content)
        try {
            upsertLocal(conflictPath, false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The copy stays on disk; the next scan/watcher pass uploads it.
            onEvent("conflict_upload_failed:$conflictPath:${e.message}")
        }
        onEvent("conflict:$normalizedPath -> $conflictPath")
        return conflictPath
    }

    /** Streaming variant of [saveConflictCopy] for large local snapshots. */
    suspend fun saveConflictCopyFromFile(normalizedPath: String, source: File): String {
        val conflictPath = uniqueConflictPath(normalizedPath)
        val dest = fileFor(conflictPath)
        suppress(conflictPath)
        SyncFileIo.copyFileStreaming(source, dest)
        try {
            upsertLocal(conflictPath, false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onEvent("conflict_upload_failed:$conflictPath:${e.message}")
        }
        onEvent("conflict:$normalizedPath -> $conflictPath")
        return conflictPath
    }

    /**
     * [localSnapshot] is a temp copy of the local content taken before
     * the pull below can overwrite the file; it is owned by the caller.
     */
    suspend fun resolveStaleConflict(
        normalizedPath: String,
        fileId: String,
        localSnapshot: File,
        oldState: LocalSyncState?
    ) {
        val base = decryptBase(fileId, oldState)
        pullChanges(fileId)
        val refreshed = dao.stateFor(fileId)
        if (refreshed == null || refreshed.isDeleted) {
            // Remote deleted the file while it was modified locally; local edit wins via upsert.
            writeAtomicFromFile(normalizedPath, fileFor(normalizedPath), localSnapshot, false)
            upsertLocal(normalizedPath, false)
            return
        }
        // The remote version may live at a renamed path; merge/resurrect
        // there instead of recreating the old path.
        val effectivePath = refreshed.path
        val target = fileFor(effectivePath)
        if (!target.exists()) {
            writeAtomicFromFile(effectivePath, target, localSnapshot, false)
            upsertLocal(effectivePath, false)
            return
        }
        if (SyncFileIo.sha256HexStreaming(localSnapshot) == SyncFileIo.sha256HexStreaming(target)) return
        if (localSnapshot.length() <= MERGE_MAX_BYTES && target.length() <= MERGE_MAX_BYTES) {
            resolveConflictContent(
                effectivePath, localSnapshot.readBytes(), target.readBytes(), base
            )
        } else {
            saveConflictCopyFromFile(effectivePath, localSnapshot)
        }
    }

    /**
     * Commit-side `path_conflict`: another active file owns this path
     * server-side. Pulls that file into place before uploading local
     * content as a conflict copy.
     */
    suspend fun resolvePathConflict(
        normalizedPath: String,
        localSnapshot: File,
        conflictingFileId: String? = null,
        expectedPathHash: String? = null,
        reportedPathHash: String? = null
    ) {
        if (reportedPathHash != null && expectedPathHash != null &&
            reportedPathHash != expectedPathHash
        ) {
            onEvent("path_conflict_hash_mismatch:$normalizedPath")
        }
        val conflictPath = uniqueConflictPath(normalizedPath)
        val conflictFile = fileFor(conflictPath)
        suppress(conflictPath)
        SyncFileIo.copyFileStreaming(localSnapshot, conflictFile)
        // Remove the local file at the original path so the remote file can be pulled cleanly.
        val original = fileFor(normalizedPath)
        if (original.exists()) original.delete()
        pullChanges(conflictingFileId)
        if (conflictingFileId != null && dao.stateFor(conflictingFileId) == null) {
            onEvent("path_conflict_unseen:$normalizedPath:$conflictingFileId")
        }
        upsertLocal(conflictPath, false)
        onEvent("conflict:$normalizedPath -> $conflictPath")
    }

    /**
     * Preserves the local side of a remote-vs-dirty conflict: three-way
     * merge when both sides are small text, otherwise a conflict copy.
     * Remote content is already written at [normalizedPath].
     */
    suspend fun preserveLocalConflict(
        normalizedPath: String,
        fileId: String,
        localSnapshot: File,
        remoteSizeBytes: Long,
        remoteWholeSha256: String,
        existingById: LocalSyncState?
    ) {
        if (SyncFileIo.sha256HexStreaming(localSnapshot) == remoteWholeSha256) return
        val base = decryptBase(fileId, existingById)
        if (localSnapshot.length() <= MERGE_MAX_BYTES &&
            remoteSizeBytes <= MERGE_MAX_BYTES
        ) {
            val remoteBytes = fileFor(normalizedPath).readBytes()
            resolveConflictContent(
                normalizedPath, localSnapshot.readBytes(), remoteBytes, base
            )
        } else {
            saveConflictCopyFromFile(normalizedPath, localSnapshot)
        }
    }

    private suspend fun resolveConflictContent(
        normalizedPath: String,
        localContent: ByteArray,
        remoteContent: ByteArray,
        base: ByteArray?
    ) {
        if (localContent.contentEquals(remoteContent)) return
        // Strict UTF-8 on all three sides: GBK/Latin-1 content must go
        // to a conflict copy byte-for-byte, never through a lenient
        // decode that would replace invalid sequences with U+FFFD.
        val baseText = base?.let { ThreeWayMerge.decodeUtf8Strict(it) }
        val localText = ThreeWayMerge.decodeUtf8Strict(localContent)
        val remoteText = ThreeWayMerge.decodeUtf8Strict(remoteContent)
        val merged = if (baseText != null && localText != null && remoteText != null &&
            localContent.size <= MERGE_MAX_BYTES && remoteContent.size <= MERGE_MAX_BYTES
        ) {
            ThreeWayMerge.merge(baseText, localText, remoteText)
        } else {
            null
        }
        if (merged != null) {
            val target = fileFor(normalizedPath)
            writeAtomic(normalizedPath, target, merged.encodeToByteArray())
            onEvent("merged:$normalizedPath")
            upsertLocal(normalizedPath, false)
            return
        }
        saveConflictCopy(normalizedPath, localContent)
    }

    private fun decryptBase(fileId: String, state: LocalSyncState?): ByteArray? =
        state?.baseContentEncrypted?.let {
            try {
                E2eeEngine.decryptBaseSnapshot(contentKey, vaultId, fileId, it)
            } catch (_: Exception) {
                null
            }
        }

    suspend fun uniqueConflictPath(normalizedPath: String): String {
        val dir = normalizedPath.substringBeforeLast('/', "")
        val name = normalizedPath.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val ts = CONFLICT_TS_FORMAT.format(LocalDateTime.now())
        val baseName = "$stem.conflict-$deviceId-$ts$ext"
        var candidate = if (dir.isEmpty()) baseName else "$dir/$baseName"
        var counter = 2
        // Also avoid paths already tracked in the DB (including
        // tombstones) whose file is currently absent: reusing one
        // would silently take over that fileId's path slot.
        while (fileFor(candidate).exists() || dao.stateForPath(vaultId, candidate) != null ||
            dao.caseVariantStates(vaultId, candidate).any { !it.isDeleted }
        ) {
            val suffix = "-$counter"
            val altName = if (dot > 0) {
                "$stem.conflict-$deviceId-$ts$suffix$ext"
            } else {
                "$baseName-$counter"
            }
            candidate = if (dir.isEmpty()) altName else "$dir/$altName"
            counter++
        }
        return candidate
    }

    companion object {
        // Base snapshots are kept for every file the merge would
        // accept, so the two caps stay equal. Capped at 1 MiB (above
        // the old 512 KiB floor, while staying safely below Android
        // SQLite's 2 MiB CursorWindow row limit after AEAD overhead).
        const val MERGE_MAX_BYTES = 1024L * 1024
        private val CONFLICT_TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
