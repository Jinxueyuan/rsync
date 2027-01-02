package com.rsync.shared.sync

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.EncryptedMetaPlain
import com.rsync.shared.db.ChunkRef
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.SyncDao
import com.rsync.shared.db.decodeChunks
import com.rsync.shared.db.encodeChunks
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.protocol.CommitMutation
import com.rsync.shared.protocol.CommitRequest
import com.rsync.shared.protocol.CommitResponse
import com.rsync.shared.protocol.newFileId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import java.io.File
import java.security.MessageDigest

/**
 * Coordinates local filesystem change batches, startup guarded scans,
 * chunked encrypted uploads, and local deletion commits on behalf of
 * [SyncEngine].
 */
internal class SyncLocalUploader(
    private val vaultId: String,
    private val deviceId: String,
    private val rootDir: File,
    private val api: ApiClient,
    private val dao: SyncDao,
    private val contentKey: ByteArray,
    private val pathKey: ByteArray,
    private val pathMacKey: ByteArray,
    private val uploadSemaphore: Semaphore,
    private val nowMillis: () -> Long,
    private val isVaultDeleted: () -> Boolean,
    private val apiPaused: () -> Boolean,
    private val uploadsPaused: () -> Boolean,
    private val noteApiError: (Exception) -> Boolean,
    private val servicePendingPull: suspend () -> Unit,
    private val pullAfterCommit: suspend (Long) -> Unit,
    private val pullChanges: suspend (String?) -> Unit,
    private val fileFor: (String) -> File,
    private val relativePath: (File) -> String,
    private val skipInternal: (String) -> Boolean,
    private val normalizeOrNull: (String) -> String?,
    private val isSymlink: (File) -> Boolean,
    private val hasSymlinkAncestor: (String) -> Boolean,
    private val canonicalizeOnDisk: (String, String) -> Boolean,
    private val isSuppressed: (String) -> Boolean,
    private val readSentinel: () -> String?,
    private val writeSentinel: () -> Boolean,
    private val detectRenamesInBatch: suspend (Set<String>) -> Unit,
    private val tryDirectoryRenames: suspend (List<DisappearedFile>, List<String>) -> DirectoryRenameOutcome,
    private val uploadDirectoryContents: suspend (String) -> Unit,
    private val deleteStatesUnderDirectory: suspend (String) -> Unit,
    private val streamChunks: suspend (File, suspend (Int, ByteArray) -> Unit) -> Unit,
    private val uploadBlobWithRetry: suspend (String, ByteArray) -> Unit,
    private val repairMissingBlobs: suspend (File, String, MutableList<ChunkRef>, Set<String>, String) -> Boolean,
    private val snapshotLocalFile: (File) -> File,
    private val resolveStaleConflict: suspend (String, String, File, LocalSyncState?) -> Unit,
    private val resolvePathConflict: suspend (String, File, String?, String, String?) -> Unit,
    private val onEvent: (String) -> Unit
) {
    suspend fun processLocalPathsBatch(paths: Set<String>) {
        try {
            detectRenamesInBatch(paths)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (noteApiError(e)) return
            onEvent("rename_detect_failed:${e.message}")
        }
        for (raw in paths) {
            if (isVaultDeleted()) break
            servicePendingPull()
            if (isVaultDeleted()) break
            val path = normalizeOrNull(raw) ?: continue
            if (skipInternal(path)) continue
            if (isSuppressed(path)) continue
            val rawFile = fileFor(raw.replace('\\', '/'))
            if (isSymlink(rawFile) || isSymlink(fileFor(path))) {
                onEvent("symlink_skipped:$path")
                continue
            }
            if (rawFile.exists() && !canonicalizeOnDisk(raw.replace('\\', '/'), path)) {
                continue
            }
            val target = fileFor(path)
            when {
                target.isFile -> {
                    if (uploadsPaused()) {
                        onEvent("upload_paused:$path")
                        continue
                    }
                    try {
                        handleLocalUpsert(path, forceReencrypt = false)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (noteApiError(e)) break
                        onEvent("upload_failed:$path:${e.message}")
                    }
                }
                target.isDirectory -> {
                    uploadDirectoryContents(path)
                }
                else -> {
                    if (apiPaused()) {
                        onEvent("delete_paused:$path")
                        continue
                    }
                    try {
                        handleLocalDelete(path)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (noteApiError(e)) break
                        onEvent("delete_failed:$path:${e.message}")
                    }
                    if (!isVaultDeleted()) deleteStatesUnderDirectory(path)
                }
            }
        }
    }

    suspend fun scanLocalGuarded() {
        if (!rootDir.isDirectory) {
            onEvent("scan_delete_aborted:root_missing:${rootDir.path}")
            return
        }
        val diskFiles = linkedMapOf<String, String>()
        val collidingPaths = mutableSetOf<String>()
        val walkErrors = mutableListOf<String>()
        rootDir.walkTopDown()
            .onEnter { it == rootDir || !isSymlink(it) }
            .onFail { file, e -> walkErrors.add("${file.path}:${e.message}") }
            .forEach { file ->
                if (file.isFile && !isSymlink(file)) {
                    val rel = relativePath(file)
                    if (!skipInternal(rel)) {
                        val normalized = normalizeOrNull(rel) ?: return@forEach
                        val previous = diskFiles.put(normalized, rel)
                        if (previous != null && previous != rel) {
                            collidingPaths.add(normalized)
                            onEvent("path_collision:$previous vs $rel")
                        }
                    }
                }
            }
        val byLowerCase = diskFiles.keys.groupBy { it.lowercase() }
        for ((_, variants) in byLowerCase) {
            if (variants.size > 1) {
                collidingPaths.addAll(variants)
                onEvent("path_case_collision:${variants.joinToString(",")}")
            }
        }
        val diskPaths = diskFiles.keys
        val summaries = dao.stateSummariesForVault(vaultId)
        val activeStates = summaries.filter { !it.isDeleted }
        var pendingDeletes = activeStates.filter { it.path !in diskPaths }
        val deleteThreshold = maxOf(10, activeStates.size / 2)
        val sentinel = readSentinel()
        var mappedNewPaths = emptySet<String>()
        if (walkErrors.isEmpty() && (sentinel == null || sentinel == vaultId) &&
            pendingDeletes.isNotEmpty()
        ) {
            val statePaths = summaries.map { it.path }.toSet()
            val appearedPaths = diskPaths.filter { path ->
                path !in statePaths && path !in collidingPaths &&
                    canonicalizeOnDisk(diskFiles.getValue(path), path)
            }
            if (appearedPaths.isNotEmpty()) {
                try {
                    val outcome = tryDirectoryRenames(
                        pendingDeletes.map {
                            DisappearedFile(it.path, it.fileId, it.wholePlainSha256, it.localSizeBytes)
                        },
                        appearedPaths
                    )
                    mappedNewPaths = outcome.mappedNewPaths
                    if (outcome.mappedOldPaths.isNotEmpty()) {
                        pendingDeletes = pendingDeletes
                            .filter { it.path !in outcome.mappedOldPaths }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onEvent("rename_detect_failed:${e.message}")
                }
            }
        }
        var abortReason: String? = when {
            walkErrors.isNotEmpty() ->
                "walk_error:${walkErrors.first()}:errors=${walkErrors.size}"
            sentinel != null && sentinel != vaultId ->
                "sentinel_mismatch"
            sentinel == null && diskPaths.isEmpty() && activeStates.size > 10 ->
                "empty_root_without_sentinel:tracked=${activeStates.size}"
            pendingDeletes.size > deleteThreshold ->
                "bulk_delete:pending=${pendingDeletes.size}:tracked=${activeStates.size}:threshold=$deleteThreshold"
            else -> null
        }
        if (abortReason == null && sentinel == null && !writeSentinel()) {
            abortReason = "sentinel_write_failed"
        }
        if (abortReason != null) {
            onEvent("scan_delete_aborted:$abortReason")
        }
        for ((path, actualRel) in diskFiles) {
            if (isVaultDeleted()) return
            if (path in collidingPaths) continue
            if (path in mappedNewPaths) continue
            if (uploadsPaused()) {
                onEvent("upload_paused:$path")
                break
            }
            servicePendingPull()
            if (!canonicalizeOnDisk(actualRel, path)) continue
            try {
                handleLocalUpsert(path, forceReencrypt = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) return
                onEvent("upload_failed:$path:${e.message}")
            }
        }
        if (abortReason != null) return
        for (state in pendingDeletes) {
            if (isVaultDeleted() || apiPaused()) return
            servicePendingPull()
            if (fileFor(state.path).isFile) continue
            try {
                handleLocalDelete(state.path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) return
                onEvent("delete_failed:${state.path}:${e.message}")
            }
        }
    }

    suspend fun handleLocalUpsert(path: String, forceReencrypt: Boolean) {
        val target = fileFor(path)
        if (!target.exists() || !target.isFile) return
        val normalized = normalizeOrNull(path) ?: return
        if (isSymlink(target) || hasSymlinkAncestor(normalized)) {
            onEvent("symlink_skipped:$normalized")
            return
        }
        val existingState = dao.stateForPath(vaultId, normalized)
        if (existingState == null) {
            val variant = dao.caseVariantStates(vaultId, normalized)
                .firstOrNull { !it.isDeleted }
            if (variant != null) {
                onEvent("path_case_collision:$normalized vs ${variant.path}")
                return
            }
        }
        val fileId = existingState?.fileId ?: newFileId()
        val sizeBefore = target.length()
        val mtimeBefore = target.lastModified()

        if (existingState != null && !existingState.isDeleted &&
            existingState.path == normalized &&
            existingState.wholePlainSha256.isNotEmpty() &&
            existingState.localMtimeMs == mtimeBefore &&
            existingState.localSizeBytes == sizeBefore
        ) {
            return
        }

        if (exceedsEncryptedMetaLimit(sizeBefore, mtimeBefore)) {
            onEvent(
                "file_too_large_for_encrypted_meta:$normalized:size_bytes=$sizeBefore" +
                    ":chunks=${chunkCountForSize(sizeBefore)}" +
                    ":encrypted_meta_chars=" +
                    encryptedMetaChars(
                        chunkCountForSize(sizeBefore), mtimeBefore, sizeBefore
                    ) +
                    ":limit=$MAX_ENCRYPTED_META_CHARS"
            )
            return
        }

        val previousChunks = if (existingState != null) {
            decodeChunks(existingState.chunksJson)
        } else {
            emptyList()
        }

        val wholeDigest = MessageDigest.getInstance("SHA-256")
        val plannedRefs = mutableListOf<ChunkRef>()
        val needsEncrypt = mutableListOf<Boolean>()
        streamChunks(target) { index, chunk ->
            wholeDigest.update(chunk)
            val chunkPlainHash = SyncFileIo.sha256Hex(chunk)
            val previous = if (!forceReencrypt && index < previousChunks.size &&
                previousChunks[index].plainHash == chunkPlainHash
            ) {
                previousChunks[index]
            } else {
                null
            }
            if (previous != null) {
                plannedRefs.add(previous)
                needsEncrypt.add(false)
            } else {
                plannedRefs.add(ChunkRef(cipherHash = "", plainHash = chunkPlainHash))
                needsEncrypt.add(true)
            }
        }
        val plainHash = wholeDigest.digest().joinToString("") { "%02x".format(it) }
        checkFileUnchanged(target, sizeBefore, mtimeBefore, normalized)

        if (existingState != null && !existingState.isDeleted &&
            existingState.path == normalized && existingState.wholePlainSha256 == plainHash
        ) {
            if (existingState.localMtimeMs != mtimeBefore ||
                existingState.localSizeBytes != sizeBefore
            ) {
                dao.upsertStateDedup(
                    existingState.copy(localMtimeMs = mtimeBefore, localSizeBytes = sizeBefore)
                )
            }
            return
        }

        val reusedHashes = plannedRefs
            .filterIndexed { index, _ -> !needsEncrypt[index] }
            .map { it.cipherHash }
            .distinct()
        if (reusedHashes.isNotEmpty()) {
            val missing = mutableSetOf<String>()
            for (batch in reusedHashes.chunked(200)) {
                missing.addAll(api.missingBlobs(vaultId, batch))
            }
            for (index in plannedRefs.indices) {
                if (!needsEncrypt[index] && plannedRefs[index].cipherHash in missing) {
                    needsEncrypt[index] = true
                }
            }
        }

        val uploadStartedAtMs = nowMillis()
        val refs = arrayOfNulls<ChunkRef>(plannedRefs.size)
        for (index in plannedRefs.indices) {
            if (!needsEncrypt[index]) refs[index] = plannedRefs[index]
        }
        if (needsEncrypt.any { it }) {
            coroutineScope {
                val uploads = mutableListOf<Deferred<Unit>>()
                streamChunks(target) { index, chunk ->
                    val planned = plannedRefs.getOrNull(index)
                        ?: throw IllegalStateException("file grew during upload: $normalized")
                    if (SyncFileIo.sha256Hex(chunk) != planned.plainHash) {
                        throw IllegalStateException("file changed during upload: $normalized")
                    }
                    if (needsEncrypt[index]) {
                        uploadSemaphore.acquire()
                        uploads.add(async {
                            try {
                                val encrypted = E2eeEngine.encryptChunk(
                                    contentKey, vaultId, fileId, index, chunk
                                )
                                refs[index] = ChunkRef(
                                    encrypted.ciphertextSha256, encrypted.plainSha256
                                )
                                uploadBlobWithRetry(encrypted.ciphertextSha256, encrypted.wire)
                            } finally {
                                uploadSemaphore.release()
                            }
                        })
                    }
                }
                uploads.awaitAll()
            }
        }
        checkFileUnchanged(target, sizeBefore, mtimeBefore, normalized)
        val finalRefs = refs
            .map { it ?: throw IllegalStateException("missing chunk ref for $normalized") }
            .toMutableList()

        if (finalRefs.isNotEmpty() &&
            nowMillis() - uploadStartedAtMs >= BLOB_GRACE_RECHECK_MS
        ) {
            val missing = mutableSetOf<String>()
            for (batch in finalRefs.map { it.cipherHash }.distinct().chunked(200)) {
                missing.addAll(api.missingBlobs(vaultId, batch))
            }
            if (missing.isNotEmpty()) {
                repairMissingBlobs(target, fileId, finalRefs, missing, normalized)
                checkFileUnchanged(target, sizeBefore, mtimeBefore, normalized)
            }
        }

        val encryptedPath = E2eeEngine.encryptPath(pathKey, vaultId, fileId, normalized)
        val pathHash = E2eeEngine.pathHash(pathMacKey, normalized)
        val meta = EncryptedMetaPlain(
            clientMtimeMs = mtimeBefore,
            plainSizeBytes = sizeBefore,
            chunkPlainHashes = finalRefs.map { it.plainHash }
        )
        val encryptedMeta = E2eeEngine.encryptMeta(pathKey, vaultId, fileId, meta)
        val ciphertextBytes = sizeBefore + CHUNK_WIRE_OVERHEAD_BYTES.toLong() * finalRefs.size
        val baseRevision = existingState?.revision ?: 0L

        var response: CommitResponse? = null
        var repairs = 0
        while (response == null) {
            val mutation = CommitMutation(
                op = "upsert",
                fileId = fileId,
                baseRevision = baseRevision,
                encryptedPath = encryptedPath,
                pathHash = pathHash,
                encryptedMeta = encryptedMeta,
                ciphertextBytes = ciphertextBytes,
                chunks = finalRefs.map { it.cipherHash }
            )
            try {
                response = api.commit(vaultId, CommitRequest(deviceId, listOf(mutation)))
            } catch (e: ApiException) {
                when (e.code) {
                    "stale_revision" -> {
                        val snapshot = snapshotLocalFile(target)
                        try {
                            resolveStaleConflict(normalized, fileId, snapshot, existingState)
                        } finally {
                            snapshot.delete()
                        }
                        return
                    }
                    "path_conflict" -> {
                        val snapshot = snapshotLocalFile(target)
                        try {
                            resolvePathConflict(
                                normalized,
                                snapshot,
                                e.details?.conflictingFileId,
                                pathHash,
                                e.details?.pathHash
                            )
                        } finally {
                            snapshot.delete()
                        }
                        return
                    }
                    "missing_blobs" -> {
                        val missing = e.details?.missingBlobs?.toSet().orEmpty()
                        val repaired = missing.isNotEmpty() &&
                            repairs < MAX_MISSING_BLOB_REPAIRS &&
                            repairMissingBlobs(target, fileId, finalRefs, missing, normalized)
                        if (repaired) {
                            repairs++
                            checkFileUnchanged(target, sizeBefore, mtimeBefore, normalized)
                            continue
                        }
                        if (missing.isEmpty() && !forceReencrypt) {
                            handleLocalUpsert(normalized, forceReencrypt = true)
                            return
                        }
                        noteApiError(e)
                        throw e
                    }
                    else -> {
                        noteApiError(e)
                        throw e
                    }
                }
            }
        }
        val commitResponse = response
        val result = commitResponse.results.firstOrNull() ?: return
        val baseSnapshot = if (sizeBefore <= BASE_SNAPSHOT_MAX_BYTES) {
            val bytes = target.readBytes()
            if (ThreeWayMerge.isProbablyText(bytes)) {
                E2eeEngine.encryptBaseSnapshot(contentKey, vaultId, fileId, bytes)
            } else {
                null
            }
        } else {
            null
        }
        val newState = LocalSyncState(
            fileId = fileId,
            vaultId = vaultId,
            path = normalized,
            revision = result.revision,
            versionId = result.versionId,
            encryptedPath = encryptedPath,
            encryptedMeta = encryptedMeta,
            ciphertextBytes = ciphertextBytes,
            localMtimeMs = mtimeBefore,
            localSizeBytes = sizeBefore,
            wholePlainSha256 = plainHash,
            chunksJson = encodeChunks(finalRefs),
            isDeleted = false,
            baseContentEncrypted = baseSnapshot,
            updatedAt = nowMillis()
        )
        dao.upsertStateDedup(newState)
        onEvent("uploaded:$normalized")
        pullAfterCommit(commitResponse.cursor)
    }

    suspend fun handleLocalDelete(path: String) {
        val state = dao.stateForPath(vaultId, path) ?: return
        if (state.isDeleted) return
        val response = try {
            api.commit(
                vaultId,
                CommitRequest(
                    deviceId,
                    listOf(CommitMutation(op = "delete", fileId = state.fileId, baseRevision = state.revision))
                )
            )
        } catch (e: ApiException) {
            if (e.code == "stale_revision") {
                pullChanges(state.fileId)
                val refreshed = dao.stateFor(state.fileId)
                if (refreshed != null && !refreshed.isDeleted) {
                    onEvent("delete_conflict:$path")
                } else {
                    onEvent("deleted:$path")
                }
                return
            }
            noteApiError(e)
            throw e
        }
        val result = response.results.firstOrNull() ?: return
        dao.upsertStateDedup(
            state.copy(
                isDeleted = true,
                revision = result.revision,
                versionId = result.versionId,
                baseContentEncrypted = null,
                updatedAt = nowMillis()
            )
        )
        onEvent("deleted:$path")
        pullAfterCommit(response.cursor)
    }

    private fun checkFileUnchanged(target: File, sizeBefore: Long, mtimeBefore: Long, path: String) {
        if (!target.isFile || target.length() != sizeBefore || target.lastModified() != mtimeBefore) {
            throw IllegalStateException("file changed during upload: $path")
        }
    }

    companion object {
        const val BASE_SNAPSHOT_MAX_BYTES = SyncConflictResolver.MERGE_MAX_BYTES
        const val BLOB_GRACE_RECHECK_MS = 90_000L
        const val MAX_MISSING_BLOB_REPAIRS = 3
    }
}
