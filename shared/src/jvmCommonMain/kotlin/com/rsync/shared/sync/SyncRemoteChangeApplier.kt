package com.rsync.shared.sync

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.EncryptedMetaPlain
import com.rsync.shared.db.ChunkRef
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.encodeChunks
import com.rsync.shared.db.SyncDao
import com.rsync.shared.network.ApiClient
import com.rsync.shared.protocol.ChangeItem
import com.rsync.shared.protocol.newFileId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Applies remote changelog entries to local disk and [SyncDao] state,
 * including bounded-parallel chunk downloads, integrity verification,
 * remote-delete dirty-file preservation, case-collision preservation,
 * and conflict-copy creation.
 */
internal class SyncRemoteChangeApplier(
    private val vaultId: String,
    private val tmpDir: File,
    private val api: ApiClient,
    private val dao: SyncDao,
    private val pathKey: ByteArray,
    private val contentKey: ByteArray,
    private val downloadSemaphore: Semaphore,
    private val conflictResolver: SyncConflictResolver,
    private val nowMillis: () -> Long,
    private val fileFor: (String) -> File,
    private val hasSymlinkAncestor: (String) -> Boolean,
    private val suppress: (String) -> Unit,
    private val isSuppressed: (String) -> Boolean,
    private val isLocalDirty: (LocalSyncState, File) -> Boolean,
    private val snapshotLocalFile: (File) -> File,
    private val writeAtomicFromFile: (normalizedPath: String, target: File, source: File, moveSource: Boolean) -> Unit,
    private val upsertLocal: suspend (path: String, forceReencrypt: Boolean) -> Unit,
    private val onEvent: (String) -> Unit
) {
    private class DownloadedContent(
        val file: File,
        val sizeBytes: Long,
        val wholeSha256: String,
        val baseSnapshot: ByteArray?
    )

    suspend fun applyRemoteChange(change: ChangeItem, forceFileId: String?) {
        val existingById = dao.stateFor(change.fileId)
        // Already-applied change (typically our own commit echo seen by the
        // pull-after-commit): the local state already records this exact
        // version, so re-applying would at best re-download and at worst
        // treat a newer local edit as a conflict against ourselves.
        if (existingById != null && existingById.versionId.isNotEmpty() &&
            existingById.versionId == change.versionId &&
            existingById.revision >= change.revision
        ) {
            return
        }
        // Snapshot fields are null when the version this changelog row
        // points at was purged (protocol 4.5). A purged delete is still
        // fully applicable by fileId against local state; a purged
        // upsert's content is gone and the version was superseded (or
        // the file later deleted), so it is acknowledged, not treated
        // as a poison change that wedges/skips with data loss.
        val normalizedPath = change.encryptedPath?.let {
            E2eeEngine.decryptPath(pathKey, vaultId, change.fileId, it)
        }
        val stateAtPath = normalizedPath?.let { dao.stateForPath(vaultId, it) }

        if (change.op == "delete" || change.deletedAt != null) {
            val owner = existingById ?: if (stateAtPath?.fileId == change.fileId) stateAtPath else null
            if (owner != null) {
                val preserveDirty = forceFileId != change.fileId
                val conflictSnapshots = mutableListOf<Pair<String, File>>()
                val savedHashes = mutableSetOf<String>()
                for (candidate in listOfNotNull(owner.path, normalizedPath).distinct()) {
                    if (candidate != owner.path && stateAtPath?.fileId != change.fileId) continue
                    val candidateFile = fileFor(candidate)
                    if (!candidateFile.exists() || !candidateFile.isFile) continue
                    if (preserveDirty && isLocalDirty(owner, candidateFile)) {
                        val hash = SyncFileIo.sha256HexStreaming(candidateFile)
                        if (savedHashes.add(hash)) {
                            conflictSnapshots.add(candidate to snapshotLocalFile(candidateFile))
                        }
                    }
                    suppress(candidate)
                    candidateFile.delete()
                }
                dao.upsertStateAndAdvanceCursor(
                    owner.copy(
                        path = normalizedPath ?: owner.path,
                        revision = change.revision,
                        versionId = change.versionId,
                        encryptedPath = change.encryptedPath ?: owner.encryptedPath,
                        encryptedMeta = change.encryptedMeta ?: owner.encryptedMeta,
                        ciphertextBytes = change.ciphertextBytes ?: owner.ciphertextBytes,
                        isDeleted = true,
                        baseContentEncrypted = null,
                        localMtimeMs = 0,
                        localSizeBytes = 0,
                        updatedAt = nowMillis()
                    ),
                    change.cursor,
                    nowMillis()
                )
                for ((candidate, snapshot) in conflictSnapshots) {
                    try {
                        conflictResolver.saveConflictCopyFromFile(candidate, snapshot)
                    } finally {
                        snapshot.delete()
                    }
                }
            }
            return
        }

        val encryptedMeta = change.encryptedMeta
        if (normalizedPath == null || encryptedMeta == null ||
            change.chunks == null
        ) {
            onEvent(
                "change_snapshot_purged:cursor=${change.cursor}" +
                    ":fileId=${change.fileId}:op=${change.op}"
            )
            return
        }
        val caseVariant = dao.caseVariantStates(vaultId, normalizedPath)
            .firstOrNull { it.fileId != change.fileId && !it.isDeleted }
        if (hasSymlinkAncestor(normalizedPath)) {
            throw IllegalStateException("symlink_ancestor:$normalizedPath")
        }
        val target = fileFor(normalizedPath)

        val meta = E2eeEngine.decryptMeta(pathKey, vaultId, change.fileId, encryptedMeta)
        validateDownloadMeta(change, meta)
        val downloaded = downloadToTempFile(change, meta)
        var downloadedConsumed = false
        try {
            if (caseVariant != null) {
                val destination = conflictResolver.uniqueConflictPath(normalizedPath)
                val dirtySnapshot = if (forceFileId != change.fileId &&
                    existingById != null && !existingById.isDeleted
                ) {
                    fileFor(existingById.path)
                        .takeIf { it.isFile && isLocalDirty(existingById, it) }
                        ?.let { snapshotLocalFile(it) }
                } else {
                    null
                }
                try {
                    writeAtomicFromFile(
                        destination, fileFor(destination), downloaded.file, true
                    )
                    downloadedConsumed = true
                    val preservedState = buildRemoteState(
                        change, destination, meta, downloaded
                    ).copy(wholePlainSha256 = "", localMtimeMs = 0L)
                    dao.upsertStateAndAdvanceCursor(
                        preservedState, change.cursor, nowMillis()
                    )
                    onEvent(
                        "path_case_collision_preserved:$normalizedPath" +
                            " vs ${caseVariant.path} -> $destination"
                    )
                    val oldPath = existingById?.path?.takeIf {
                        it != destination &&
                            it.lowercase() != caseVariant.path.lowercase()
                    }
                    if (oldPath != null) {
                        val oldFile = fileFor(oldPath)
                        if (oldFile.exists()) {
                            suppress(oldPath)
                            oldFile.delete()
                        }
                    }
                    if (dirtySnapshot != null && existingById != null &&
                        SyncFileIo.sha256HexStreaming(dirtySnapshot) != downloaded.wholeSha256
                    ) {
                        conflictResolver.saveConflictCopyFromFile(existingById.path, dirtySnapshot)
                    }
                    try {
                        upsertLocal(destination, false)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onEvent("case_collision_rename_failed:$destination:${e.message}")
                    }
                } finally {
                    dirtySnapshot?.delete()
                }
                return
            }
            val oldPath = existingById?.path?.takeIf { it != normalizedPath }
            val trackedDirty = existingById != null && run {
                when {
                    oldPath != null -> isLocalDirty(existingById, fileFor(oldPath))
                    existingById.isDeleted ->
                        target.exists() && target.isFile && !isSuppressed(normalizedPath)
                    !target.exists() || !target.isFile -> false
                    isSuppressed(normalizedPath) -> false
                    else -> isLocalDirty(existingById, target)
                }
            }
            val otherTrackedAtPath = stateAtPath != null && stateAtPath.fileId != change.fileId
            val untrackedCollision = existingById == null && stateAtPath == null &&
                target.exists() && target.isFile

            if (forceFileId != change.fileId && (trackedDirty || otherTrackedAtPath)) {
                val localSnapshot: File? = when {
                    trackedDirty && oldPath != null ->
                        fileFor(oldPath).takeIf { it.exists() && it.isFile }
                            ?.let { snapshotLocalFile(it) }
                    target.exists() && target.isFile -> snapshotLocalFile(target)
                    else -> null
                }
                val displacedSnapshot: File? = if (otherTrackedAtPath && trackedDirty &&
                    oldPath != null && target.exists() && target.isFile
                ) {
                    snapshotLocalFile(target)
                } else {
                    null
                }
                try {
                    writeAtomicFromFile(normalizedPath, target, downloaded.file, true)
                    downloadedConsumed = true
                    val newState = buildRemoteState(change, normalizedPath, meta, downloaded)
                    dao.upsertStateAndAdvanceCursor(newState, change.cursor, nowMillis())
                    if (localSnapshot != null) {
                        conflictResolver.preserveLocalConflict(
                            normalizedPath = normalizedPath,
                            fileId = change.fileId,
                            localSnapshot = localSnapshot,
                            remoteSizeBytes = downloaded.sizeBytes,
                            remoteWholeSha256 = downloaded.wholeSha256,
                            existingById = existingById
                        )
                    }
                    if (oldPath != null) {
                        val oldFile = fileFor(oldPath)
                        if (oldFile.exists()) {
                            suppress(oldPath)
                            oldFile.delete()
                        }
                    }
                    if (displacedSnapshot != null &&
                        SyncFileIo.sha256HexStreaming(displacedSnapshot) != downloaded.wholeSha256
                    ) {
                        conflictResolver.saveConflictCopyFromFile(normalizedPath, displacedSnapshot)
                    }
                } finally {
                    localSnapshot?.delete()
                    displacedSnapshot?.delete()
                }
                return
            }

            var pendingConflictSnapshot: File? = null
            if (untrackedCollision) {
                if (SyncFileIo.sha256HexStreaming(target) != downloaded.wholeSha256) {
                    pendingConflictSnapshot = snapshotLocalFile(target)
                }
            }
            try {
                writeAtomicFromFile(normalizedPath, target, downloaded.file, true)
                downloadedConsumed = true
                if (oldPath != null) {
                    val oldFile = fileFor(oldPath)
                    if (oldFile.exists()) {
                        suppress(oldPath)
                        oldFile.delete()
                    }
                }
                val newState = buildRemoteState(change, normalizedPath, meta, downloaded)
                dao.upsertStateAndAdvanceCursor(newState, change.cursor, nowMillis())
                onEvent("downloaded:$normalizedPath")
                if (pendingConflictSnapshot != null) {
                    conflictResolver.saveConflictCopyFromFile(normalizedPath, pendingConflictSnapshot)
                }
            } finally {
                pendingConflictSnapshot?.delete()
            }
        } finally {
            if (!downloadedConsumed) downloaded.file.delete()
        }
    }

    private fun buildRemoteState(
        change: ChangeItem,
        normalizedPath: String,
        meta: EncryptedMetaPlain,
        downloaded: DownloadedContent
    ): LocalSyncState {
        val target = fileFor(normalizedPath)
        val chunks = requireNotNull(change.chunks) { "purged snapshot for ${change.fileId}" }
        val refs = chunks.mapIndexed { index, cipherHash ->
            ChunkRef(cipherHash, meta.chunkPlainHashes[index])
        }
        return LocalSyncState(
            fileId = change.fileId,
            vaultId = vaultId,
            path = normalizedPath,
            revision = change.revision,
            versionId = change.versionId,
            encryptedPath = requireNotNull(change.encryptedPath),
            encryptedMeta = requireNotNull(change.encryptedMeta),
            ciphertextBytes = requireNotNull(change.ciphertextBytes),
            localMtimeMs = if (target.exists()) target.lastModified() else meta.clientMtimeMs,
            localSizeBytes = downloaded.sizeBytes,
            wholePlainSha256 = downloaded.wholeSha256,
            chunksJson = encodeChunks(refs),
            isDeleted = false,
            baseContentEncrypted = downloaded.baseSnapshot,
            updatedAt = nowMillis()
        )
    }

    private suspend fun downloadToTempFile(
        change: ChangeItem,
        meta: EncryptedMetaPlain
    ): DownloadedContent {
        tmpDir.mkdirs()
        val temp = File(tmpDir, "dl-${newFileId()}")
        try {
            RandomAccessFile(temp, "rw").use { raf ->
                raf.setLength(meta.plainSizeBytes)
                val channel = raf.channel
                coroutineScope {
                    val chunks = requireNotNull(change.chunks) {
                        "purged snapshot for ${change.fileId}"
                    }
                    chunks.mapIndexed { index, hash ->
                        async {
                            downloadSemaphore.withPermit {
                                val expectedPlainSize =
                                    expectedChunkPlainSize(meta.plainSizeBytes, index)
                                val wire = api.downloadBlob(vaultId, hash)
                                if (wire.size != expectedPlainSize + CHUNK_WIRE_OVERHEAD_BYTES) {
                                    throw IllegalStateException(
                                        "blob wire length ${wire.size} != expected " +
                                            "${expectedPlainSize + CHUNK_WIRE_OVERHEAD_BYTES} " +
                                            "at index $index for ${change.fileId}"
                                    )
                                }
                                if (SyncFileIo.sha256Hex(wire) != hash) {
                                    throw IllegalStateException("blob hash mismatch for $hash")
                                }
                                val plain = E2eeEngine.decryptChunk(
                                    contentKey, vaultId, change.fileId, index, wire
                                )
                                if (plain.size != expectedPlainSize) {
                                    throw IllegalStateException(
                                        "chunk plaintext length ${plain.size} != expected " +
                                            "$expectedPlainSize at index $index for ${change.fileId}"
                                    )
                                }
                                if (SyncFileIo.sha256Hex(plain) != meta.chunkPlainHashes[index]) {
                                    throw IllegalStateException(
                                        "chunk plaintext hash mismatch at index $index for ${change.fileId}"
                                    )
                                }
                                val buffer = ByteBuffer.wrap(plain)
                                var position = index.toLong() * E2eeEngine.CHUNK_SIZE
                                while (buffer.hasRemaining()) {
                                    position += channel.write(buffer, position)
                                }
                            }
                        }
                    }.awaitAll()
                }
                raf.channel.force(true)
            }
            if (temp.length() != meta.plainSizeBytes) {
                throw IllegalStateException(
                    "downloaded length ${temp.length()} != plainSizeBytes ${meta.plainSizeBytes} " +
                        "for ${change.fileId}"
                )
            }
            val wholeSha256 = SyncFileIo.sha256HexStreaming(temp)
            val baseSnapshot = if (meta.plainSizeBytes <= BASE_SNAPSHOT_MAX_BYTES) {
                val bytes = temp.readBytes()
                if (ThreeWayMerge.isProbablyText(bytes)) {
                    E2eeEngine.encryptBaseSnapshot(contentKey, vaultId, change.fileId, bytes)
                } else {
                    null
                }
            } else {
                null
            }
            return DownloadedContent(temp, meta.plainSizeBytes, wholeSha256, baseSnapshot)
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    private companion object {
        const val BASE_SNAPSHOT_MAX_BYTES = 1 * 1024 * 1024L
    }
}
