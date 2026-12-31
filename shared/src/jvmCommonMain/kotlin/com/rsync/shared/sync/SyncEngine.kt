package com.rsync.shared.sync

import com.rsync.shared.crypto.Digest
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.EncryptedMetaPlain
import com.rsync.shared.db.ChunkRef
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.PendingTransfer
import com.rsync.shared.db.SyncDatabase
import com.rsync.shared.db.VaultCursor
import com.rsync.shared.db.decodeChunks
import com.rsync.shared.db.encodeChunks
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.nowMillis
import com.rsync.shared.platform.FolderWatcher
import com.rsync.shared.platform.WsClient
import com.rsync.shared.protocol.CommitMutation
import com.rsync.shared.protocol.CommitRequest
import com.rsync.shared.protocol.ChangeItem
import com.rsync.shared.protocol.newFileId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * Three-way realtime sync engine implementing the protocol state machine:
 * local disk + Room snapshot + decrypted remote deltas.
 */
class SyncEngine(
    val vaultId: String,
    val vaultName: String,
    val rootDir: File,
    val deviceId: String,
    private val api: ApiClient,
    private val db: SyncDatabase,
    vaultKey: ByteArray,
    private val onEvent: (String) -> Unit = {},
    private val onSessionRevoked: () -> Unit = {}
) {
    private val dao = db.syncDao()
    private val subkeys = E2eeEngine.deriveSubkeys(vaultKey)
    private val contentKey = subkeys.contentKey
    private val pathKey = subkeys.pathKey
    private val pathMacKey = subkeys.pathMacKey

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val uploadSemaphore = Semaphore(4)
    private val suppressedPaths = ConcurrentHashMap<String, Long>()
    private var watcher: FolderWatcher? = null
    private var wsClient: WsClient? = null
    private val tmpDir = File(rootDir, ".sync-tmp")

    // Pull/commit coordination (all mutated only while syncMutex is held):
    // pullDepth > 0 while a pullChangesInternal loop is on the stack;
    // deferPullDepth > 0 during a batch (startup scan / watcher batch) whose
    // commits share one pull at the end instead of pulling per commit.
    private var pullDepth = 0
    private var deferPullDepth = 0
    private var deferredPullCursor: Long? = null

    /**
     * Sentinel proving this root directory is the folder previously synced for
     * this vault. Lives under .rsync-state/ (already skipped by scan/watcher).
     * Written only after a scan whose result looks plausible (see
     * scanLocalGuarded); a missing sentinel plus an empty root while the DB
     * tracks many files means "wrong/unmounted/wiped folder", not "user
     * deleted everything", so delete propagation is aborted.
     */
    private val sentinelFile: File
        get() = File(
            File(rootDir, ".rsync-state"),
            "vault-" + vaultId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".sentinel"
        )

    suspend fun start() {
        E2eeEngine.ensureInitialized()
        // Never recreate a missing root when the DB already tracks files:
        // an unmounted drive / moved folder would otherwise reappear as an
        // empty directory and the startup scan would propagate a mass delete.
        // (Callers that pre-create the directory are still covered by the
        // sentinel + bulk-delete guards in scanLocalGuarded.)
        val trackedActive = dao.statesForVault(vaultId).count { !it.isDeleted }
        if (!rootDir.isDirectory) {
            if (trackedActive > 0) {
                onEvent("root_missing:${rootDir.path}:tracked=$trackedActive")
                return
            }
            rootDir.mkdirs()
        }
        if (!rootDir.isDirectory || !rootDir.canRead()) {
            onEvent("root_unreadable:${rootDir.path}:tracked=$trackedActive")
            return
        }
        tmpDir.mkdirs()
        syncMutex.withLock {
            pullChangesInternal(forceFileId = null)
            scanLocalInternal()
        }
        watcher = FolderWatcher(rootDir) { paths -> handleLocalPaths(paths) }.also { it.start() }
        wsClient = WsClient(
            api = api,
            vaultId = vaultId,
            lastCursor = { dao.cursorFor(vaultId)?.lastCursor ?: 0L },
            onCursorAdvanced = { pullFromWebSocket() },
            onSessionRevoked = onSessionRevoked,
            onStatus = { onEvent("ws:$it") }
        ).also { it.start(scope) }
        onEvent("started:$vaultName")
    }

    fun stop() {
        watcher?.stop()
        watcher = null
        wsClient?.stop()
        wsClient = null
        scope.cancel()
    }

    private fun suppress(path: String) {
        val until = nowMillis() + 500
        suppressedPaths[path] = until
        scope.launch {
            delay(500)
            val current = suppressedPaths[path]
            if (current != null && current <= nowMillis()) suppressedPaths.remove(path)
        }
    }

    private fun isSuppressed(path: String): Boolean {
        val until = suppressedPaths[path] ?: return false
        return until > nowMillis()
    }

    private fun fileFor(normalizedPath: String): File =
        File(rootDir, normalizedPath.replace('/', File.separatorChar))

    private fun relativePath(file: File): String =
        file.relativeTo(rootDir).path.replace('\\', '/')

    private fun skipInternal(path: String): Boolean =
        path.startsWith(".sync-tmp/") || path.startsWith(".rsync-state/")

    private fun normalizeOrNull(raw: String): String? = try {
        E2eeEngine.normalizePath(raw)
    } catch (_: Exception) {
        null
    }

    // -----------------------------------------------------------------------
    // Public event entry points
    // -----------------------------------------------------------------------

    private suspend fun handleLocalPaths(paths: Set<String>) {
        syncMutex.withLock {
            E2eeEngine.ensureInitialized()
            deferPullDepth++
            try {
            for (raw in paths) {
                val path = normalizeOrNull(raw) ?: continue
                if (skipInternal(path)) continue
                if (isSuppressed(path)) continue
                val target = fileFor(path)
                if (target.exists() && target.isFile) {
                    try {
                        handleLocalUpsertInternal(path, forceReencrypt = false)
                    } catch (e: Exception) {
                        onEvent("upload_failed:$path:${e.message}")
                    }
                } else {
                    try {
                        handleLocalDeleteInternal(path)
                    } catch (e: Exception) {
                        onEvent("delete_failed:$path:${e.message}")
                    }
                }
            }
            } finally {
                deferPullDepth--
                if (deferPullDepth == 0) flushDeferredPullAfterCommit()
            }
        }
    }

    private suspend fun pullFromWebSocket() {
        syncMutex.withLock {
            try {
                pullChangesInternal(forceFileId = null)
            } catch (e: Exception) {
                onEvent("pull_failed:${e.message}")
            }
        }
    }

    // -----------------------------------------------------------------------
    // Local scanning and upload
    // -----------------------------------------------------------------------

    private suspend fun scanLocalInternal() {
        deferPullDepth++
        try {
            scanLocalGuarded()
        } finally {
            deferPullDepth--
            if (deferPullDepth == 0) flushDeferredPullAfterCommit()
        }
    }

    /**
     * Startup scan with mass-delete protection. Delete propagation (tracked
     * file missing on disk -> commit delete) is aborted for this scan, while
     * uploads of present files still proceed, when any of these hold:
     *  - the directory walk reported errors (unreadable subtree): missing
     *    files may simply be invisible, not deleted;
     *  - the sentinel exists but names a different vault (wrong folder);
     *  - no sentinel, an empty root, and >10 tracked files: the classic
     *    unmounted/wiped/wrong-folder case. Stock users upgrading (no
     *    sentinel yet) with a non-empty, plausible scan get the sentinel
     *    written below and sync normally; an empty root with <=10 tracked
     *    files is treated as a legitimate delete-all / first sync;
     *  - pending deletes exceed max(10, tracked/2): a bulk disappearance is
     *    far more likely to be a mount/permission accident than intent.
     *    Trade-off: a genuine bulk delete done while the app was closed
     *    will not propagate from the startup scan (event
     *    scan_delete_aborted:... is emitted); deleting while running, or in
     *    smaller batches, still propagates. The sentinel is only written
     *    after a plausible scan, so an aborted scan re-evaluates next start
     *    instead of blessing a wrong folder.
     */
    private suspend fun scanLocalGuarded() {
        if (!rootDir.isDirectory) {
            onEvent("scan_delete_aborted:root_missing:${rootDir.path}")
            return
        }
        val diskPaths = mutableSetOf<String>()
        val walkErrors = mutableListOf<String>()
        rootDir.walkTopDown()
            .onFail { file, e -> walkErrors.add("${file.path}:${e.message}") }
            .forEach { file ->
                if (file.isFile) {
                    val rel = relativePath(file)
                    if (!skipInternal(rel)) {
                        normalizeOrNull(rel)?.let { diskPaths.add(it) }
                    }
                }
            }
        val activeStates = dao.statesForVault(vaultId).filter { !it.isDeleted }
        val pendingDeletes = activeStates.filter { it.path !in diskPaths }
        val deleteThreshold = maxOf(10, activeStates.size / 2)
        val sentinel = readSentinel()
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
            // Cannot prove this folder on the next start; do not propagate
            // deletes from a scan we cannot bless.
            abortReason = "sentinel_write_failed"
        }
        if (abortReason != null) {
            onEvent("scan_delete_aborted:$abortReason")
        }
        for (path in diskPaths) {
            try {
                handleLocalUpsertInternal(path, forceReencrypt = false)
            } catch (e: Exception) {
                onEvent("upload_failed:$path:${e.message}")
            }
        }
        if (abortReason != null) return
        for (state in pendingDeletes) {
            try {
                handleLocalDeleteInternal(state.path)
            } catch (e: Exception) {
                onEvent("delete_failed:${state.path}:${e.message}")
            }
        }
    }

    /** Returns the vaultId recorded in the sentinel, or null if absent/unreadable-as-absent. */
    private fun readSentinel(): String? {
        val file = sentinelFile
        if (!file.isFile) return null
        return try {
            file.readText().trim().ifEmpty { "" }
        } catch (_: Exception) {
            ""
        }
    }

    private fun writeSentinel(): Boolean = try {
        sentinelFile.parentFile?.mkdirs()
        sentinelFile.writeText(vaultId + "\n")
        sentinelFile.isFile
    } catch (_: Exception) {
        false
    }

    /**
     * True when the file on disk holds content that was never synced for
     * [state]: whole-file hash compared against the synced snapshot hash
     * (mtime/size only as a fallback for legacy states without a hash, and
     * an unreadable file counts as dirty so it is preserved, not deleted).
     */
    private fun isLocalDirty(state: LocalSyncState, file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        if (state.wholePlainSha256.isNotEmpty()) {
            return try {
                Digest.sha256Hex(file.readBytes()) != state.wholePlainSha256
            } catch (_: Exception) {
                true
            }
        }
        return file.lastModified() != state.localMtimeMs ||
            file.length() != state.localSizeBytes
    }

    /** Saves [content] as a conflict copy next to [normalizedPath] and uploads it as a new file. */
    private suspend fun saveConflictCopy(normalizedPath: String, content: ByteArray): String {
        val conflictPath = uniqueConflictPath(normalizedPath)
        writeRawFile(fileFor(conflictPath), content)
        suppress(conflictPath)
        try {
            handleLocalUpsertInternal(conflictPath, forceReencrypt = false)
        } catch (e: Exception) {
            // The copy stays on disk; the next scan/watcher pass uploads it.
            onEvent("conflict_upload_failed:$conflictPath:${e.message}")
        }
        onEvent("conflict:$normalizedPath -> $conflictPath")
        return conflictPath
    }

    private fun chunkBytes(bytes: ByteArray): List<ByteArray> {
        if (bytes.isEmpty()) return emptyList()
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + E2eeEngine.CHUNK_SIZE, bytes.size)
            chunks.add(bytes.copyOfRange(offset, end))
            offset = end
        }
        return chunks
    }

    private suspend fun handleLocalUpsertInternal(path: String, forceReencrypt: Boolean) {
        val target = fileFor(path)
        if (!target.exists() || !target.isFile) return
        val normalized = normalizeOrNull(path) ?: return
        val existingState = dao.stateForPath(vaultId, normalized)
        val fileId = existingState?.fileId ?: newFileId()
        val bytes = target.readBytes()
        val mtime = target.lastModified()
        val plainHash = com.rsync.shared.crypto.Digest.sha256Hex(bytes)

        if (existingState != null && !existingState.isDeleted &&
            existingState.path == normalized && existingState.wholePlainSha256 == plainHash
        ) {
            if (existingState.localMtimeMs != mtime || existingState.localSizeBytes != bytes.size.toLong()) {
                dao.upsertState(existingState.copy(localMtimeMs = mtime, localSizeBytes = bytes.size.toLong()))
            }
            return
        }

        val plainChunks = chunkBytes(bytes)
        val previousChunks = if (existingState != null && !existingState.isDeleted) {
            decodeChunks(existingState.chunksJson)
        } else {
            emptyList()
        }
        val refs = mutableListOf<ChunkRef>()
        val wires = mutableMapOf<String, ByteArray>()
        for ((index, chunk) in plainChunks.withIndex()) {
            val chunkPlainHash = com.rsync.shared.crypto.Digest.sha256Hex(chunk)
            // Cross-version dedup is only valid at the same chunk index because the AAD binds chunk_index.
            val previous = if (!forceReencrypt && index < previousChunks.size &&
                previousChunks[index].plainHash == chunkPlainHash
            ) {
                previousChunks[index]
            } else {
                null
            }
            if (previous != null) {
                refs.add(previous)
            } else {
                val encrypted = E2eeEngine.encryptChunk(contentKey, vaultId, fileId, index, chunk)
                refs.add(ChunkRef(encrypted.ciphertextSha256, encrypted.plainSha256))
                wires[encrypted.ciphertextSha256] = encrypted.wire
            }
        }

        // Find missing blobs on the server and upload them with up to 4 concurrent streams.
        val allHashes = refs.map { it.cipherHash }.distinct()
        val missing = mutableSetOf<String>()
        for (batch in allHashes.chunked(200)) {
            missing.addAll(api.missingBlobs(vaultId, batch))
        }
        if (missing.isNotEmpty()) {
            // A reused chunk may be missing on the server; re-encrypt it with a fresh nonce.
            for (i in refs.indices) {
                val ref = refs[i]
                if (ref.cipherHash in missing && wires[ref.cipherHash] == null) {
                    val encrypted = E2eeEngine.encryptChunk(contentKey, vaultId, fileId, i, plainChunks[i])
                    refs[i] = ChunkRef(encrypted.ciphertextSha256, encrypted.plainSha256)
                    wires[encrypted.ciphertextSha256] = encrypted.wire
                    missing.add(encrypted.ciphertextSha256)
                }
            }
            val toUpload = missing.filter { wires[it] != null }
            coroutineScope {
                toUpload.map { hash ->
                    launch {
                        uploadSemaphore.withPermit {
                            api.uploadBlob(vaultId, hash, wires.getValue(hash))
                        }
                    }
                }.joinAll()
            }
        }

        val encryptedPath = E2eeEngine.encryptPath(pathKey, vaultId, fileId, normalized)
        val pathHash = E2eeEngine.pathHash(pathMacKey, normalized)
        val chunkPlainHashes = refs.map { it.plainHash }
        val meta = EncryptedMetaPlain(
            clientMtimeMs = mtime,
            plainSizeBytes = bytes.size.toLong(),
            chunkPlainHashes = chunkPlainHashes
        )
        val encryptedMeta = E2eeEngine.encryptMeta(pathKey, vaultId, fileId, meta)
        val ciphertextBytes = bytes.size.toLong() + 41L * refs.size
        val baseRevision = existingState?.revision ?: 0L

        val transferId = dao.insertTransfer(
            PendingTransfer(
                kind = "commit",
                vaultId = vaultId,
                fileId = fileId,
                path = normalized,
                createdAt = nowMillis()
            )
        )
        val mutation = CommitMutation(
            op = "upsert",
            fileId = fileId,
            baseRevision = baseRevision,
            encryptedPath = encryptedPath,
            pathHash = pathHash,
            encryptedMeta = encryptedMeta,
            ciphertextBytes = ciphertextBytes,
            chunks = refs.map { it.cipherHash }
        )
        val response = try {
            api.commit(vaultId, CommitRequest(deviceId, listOf(mutation)))
        } catch (e: ApiException) {
            when (e.code) {
                "stale_revision" -> {
                    resolveStaleConflict(normalized, fileId, bytes, existingState)
                    return
                }
                "path_conflict" -> {
                    resolvePathConflict(normalized, bytes)
                    return
                }
                "missing_blobs" -> {
                    if (!forceReencrypt) {
                        handleLocalUpsertInternal(normalized, forceReencrypt = true)
                        return
                    }
                    throw e
                }
                else -> throw e
            }
        } finally {
            dao.deleteTransfer(transferId)
        }
        val result = response.results.firstOrNull() ?: return
        val baseSnapshot = if (bytes.size <= 512 * 1024 && ThreeWayMerge.isProbablyText(bytes)) {
            E2eeEngine.encryptBaseSnapshot(contentKey, vaultId, fileId, bytes)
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
            localMtimeMs = mtime,
            localSizeBytes = bytes.size.toLong(),
            wholePlainSha256 = plainHash,
            chunksJson = encodeChunks(refs),
            isDeleted = false,
            baseContentEncrypted = baseSnapshot,
            updatedAt = nowMillis()
        )
        dao.upsertState(newState)
        onEvent("uploaded:$normalized")
        // State first (so our own echo is recognised by versionId), then pull
        // up to the commit cursor instead of jumping straight to it.
        pullAfterCommit(response.cursor)
    }

    private suspend fun handleLocalDeleteInternal(path: String) {
        val state = dao.stateForPath(vaultId, path) ?: return
        if (state.isDeleted) return
        val transferId = dao.insertTransfer(
            PendingTransfer(
                kind = "delete", vaultId = vaultId, fileId = state.fileId,
                path = path, createdAt = nowMillis()
            )
        )
        try {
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
                    pullChangesInternal(forceFileId = state.fileId)
                    val refreshed = dao.stateFor(state.fileId)
                    if (refreshed != null && !refreshed.isDeleted) {
                        // Remote updated while local deleted: keep the remote latest version.
                        onEvent("delete_conflict:$path")
                    } else {
                        onEvent("deleted:$path")
                    }
                    return
                }
                throw e
            }
            val result = response.results.firstOrNull() ?: return
            dao.upsertState(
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
        } finally {
            dao.deleteTransfer(transferId)
        }
    }

    // -----------------------------------------------------------------------
    // Conflict resolution
    // -----------------------------------------------------------------------

    private suspend fun resolveStaleConflict(
        normalizedPath: String,
        fileId: String,
        localContent: ByteArray,
        oldState: LocalSyncState?
    ) {
        val base = oldState?.baseContentEncrypted?.let {
            try {
                E2eeEngine.decryptBaseSnapshot(contentKey, vaultId, fileId, it)
            } catch (_: Exception) {
                null
            }
        }
        pullChangesInternal(forceFileId = fileId)
        val refreshed = dao.stateFor(fileId)
        if (refreshed == null || refreshed.isDeleted) {
            // Remote deleted the file while it was modified locally; local edit wins via upsert.
            writeAtomic(normalizedPath, fileFor(normalizedPath), localContent)
            handleLocalUpsertInternal(normalizedPath, forceReencrypt = false)
            return
        }
        // The remote version may live at a renamed path; merge/resurrect
        // there instead of recreating the old path.
        val effectivePath = refreshed.path
        val target = fileFor(effectivePath)
        if (!target.exists()) {
            writeAtomic(effectivePath, target, localContent)
            handleLocalUpsertInternal(effectivePath, forceReencrypt = false)
            return
        }
        val remoteContent = target.readBytes()
        resolveConflictContent(effectivePath, fileId, localContent, remoteContent, base)
    }

    private suspend fun resolvePathConflict(normalizedPath: String, localContent: ByteArray) {
        val conflictPath = uniqueConflictPath(normalizedPath)
        val conflictFile = fileFor(conflictPath)
        writeRawFile(conflictFile, localContent)
        suppress(conflictPath)
        // Remove the local file at the original path so the remote file can be pulled cleanly.
        val original = fileFor(normalizedPath)
        if (original.exists()) original.delete()
        pullChangesInternal(forceFileId = null)
        handleLocalUpsertInternal(conflictPath, forceReencrypt = false)
        onEvent("conflict:$normalizedPath -> $conflictPath")
    }

    private suspend fun resolveConflictContent(
        normalizedPath: String,
        fileId: String,
        localContent: ByteArray,
        remoteContent: ByteArray,
        base: ByteArray?
    ) {
        if (localContent.contentEquals(remoteContent)) return
        val textEligible = ThreeWayMerge.isProbablyText(localContent) &&
            ThreeWayMerge.isProbablyText(remoteContent) &&
            localContent.size <= 2 * 1024 * 1024 && remoteContent.size <= 2 * 1024 * 1024
        val merged = if (base != null && textEligible) {
            ThreeWayMerge.merge(
                base.decodeToString(),
                localContent.decodeToString(),
                remoteContent.decodeToString()
            )
        } else {
            null
        }
        if (merged != null) {
            val target = fileFor(normalizedPath)
            writeAtomic(normalizedPath, target, merged.encodeToByteArray())
            onEvent("merged:$normalizedPath")
            handleLocalUpsertInternal(normalizedPath, forceReencrypt = false)
            return
        }
        val conflictPath = uniqueConflictPath(normalizedPath)
        val conflictFile = fileFor(conflictPath)
        writeRawFile(conflictFile, localContent)
        suppress(conflictPath)
        handleLocalUpsertInternal(conflictPath, forceReencrypt = false)
        onEvent("conflict:$normalizedPath -> $conflictPath")
    }

    private fun uniqueConflictPath(normalizedPath: String): String {
        val dir = normalizedPath.substringBeforeLast('/', "")
        val name = normalizedPath.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now())
        val baseName = "$stem.conflict-$deviceId-$ts$ext"
        var candidate = if (dir.isEmpty()) baseName else "$dir/$baseName"
        var counter = 2
        while (fileFor(candidate).exists()) {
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

    // -----------------------------------------------------------------------
    // Remote pull / apply
    // -----------------------------------------------------------------------

    private suspend fun pullChangesInternal(forceFileId: String?) {
        pullDepth++
        try {
            var cursor = dao.cursorFor(vaultId)?.lastCursor ?: 0L
            var safety = 0
            while (safety++ < 1000) {
                val response = api.changes(vaultId, cursor, 100)
                for (change in response.changes) {
                    try {
                        applyRemoteChange(change, forceFileId)
                    } catch (e: Exception) {
                        onEvent("apply_failed:${change.fileId}:${e.message}")
                        throw e
                    }
                    // Monotonic: a nested pull (conflict resolution) may
                    // already have advanced the stored cursor further; never
                    // move it backwards over applied changes.
                    cursor = maxOf(cursor, change.cursor)
                    advanceCursorMonotonic(cursor)
                }
                if (!response.hasMore || response.changes.isEmpty()) {
                    if (response.latestCursor > cursor) {
                        cursor = response.latestCursor
                        advanceCursorMonotonic(cursor)
                    }
                    break
                }
            }
        } finally {
            pullDepth--
        }
    }

    private suspend fun advanceCursorMonotonic(cursor: Long) {
        val current = dao.cursorFor(vaultId)?.lastCursor ?: 0L
        if (cursor > current) {
            dao.upsertCursor(VaultCursor(vaultId, cursor, nowMillis()))
        }
    }

    /**
     * After a successful commit, pull instead of jumping the cursor to the
     * commit response cursor. Server semantics (rsync-server coordinator):
     * the changelog cursor is a per-vault AUTOINCREMENT, globally monotonic
     * across devices, and the commit response cursor is the rowid of *our*
     * changelog row. Another device's commit that landed after our last
     * pull but before ours therefore has a smaller cursor; advancing
     * straight to our cursor would skip it forever. Pulling applies those
     * intervening changes in order; our own echo is skipped in
     * applyRemoteChange by matching versionId/revision against local state.
     * A failed pull leaves the cursor behind (nothing is skipped) and the
     * next pull/WS/start retries; the commit itself already succeeded, so
     * the failure is reported as an event, not thrown as an upload failure.
     */
    private suspend fun pullAfterCommit(commitCursor: Long) {
        if (pullDepth > 0) {
            // A pull loop is already on the stack (this commit came from
            // conflict resolution while applying a change). That loop keeps
            // fetching past the change being applied, and the cursor is
            // never advanced over the intervening rows, so nothing is
            // skipped even if this commit is only picked up by a later pull.
            return
        }
        if (deferPullDepth > 0) {
            deferredPullCursor = maxOf(deferredPullCursor ?: commitCursor, commitCursor)
            return
        }
        try {
            pullChangesInternal(forceFileId = null)
        } catch (e: Exception) {
            onEvent("pull_after_commit_failed:$commitCursor:${e.message}")
        }
    }

    private suspend fun flushDeferredPullAfterCommit() {
        val cursor = deferredPullCursor ?: return
        deferredPullCursor = null
        pullAfterCommit(cursor)
    }

    private suspend fun applyRemoteChange(change: ChangeItem, forceFileId: String?) {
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
        val normalizedPath = E2eeEngine.decryptPath(pathKey, vaultId, change.fileId, change.encryptedPath)
        val target = fileFor(normalizedPath)
        val stateAtPath = dao.stateForPath(vaultId, normalizedPath)

        if (change.op == "delete" || change.deletedAt != null) {
            val owner = existingById ?: if (stateAtPath?.fileId == change.fileId) stateAtPath else null
            if (owner != null) {
                // Preserve unsynced local edits before honouring the remote
                // delete: a dirty file is first saved (and uploaded) as a
                // conflict copy, then the original is removed. When this
                // pull is forced by stale-conflict resolution the caller
                // already holds the local content and resurrects it, so
                // copying here would duplicate it.
                val preserveDirty = forceFileId != change.fileId
                val conflictCopies = mutableListOf<Pair<String, ByteArray>>()
                val savedHashes = mutableSetOf<String>()
                for (candidate in listOf(owner.path, normalizedPath).distinct()) {
                    if (candidate != owner.path && stateAtPath?.fileId != change.fileId) continue
                    val candidateFile = fileFor(candidate)
                    if (!candidateFile.exists() || !candidateFile.isFile) continue
                    if (preserveDirty && isLocalDirty(owner, candidateFile)) {
                        val bytes = candidateFile.readBytes()
                        if (savedHashes.add(Digest.sha256Hex(bytes))) {
                            conflictCopies.add(candidate to bytes)
                        }
                    }
                    suppress(candidate)
                    candidateFile.delete()
                }
                dao.upsertState(
                    owner.copy(
                        path = normalizedPath,
                        revision = change.revision,
                        versionId = change.versionId,
                        encryptedPath = change.encryptedPath,
                        encryptedMeta = change.encryptedMeta,
                        ciphertextBytes = change.ciphertextBytes,
                        isDeleted = true,
                        baseContentEncrypted = null,
                        localMtimeMs = 0,
                        localSizeBytes = 0,
                        updatedAt = nowMillis()
                    )
                )
                for ((candidate, bytes) in conflictCopies) {
                    saveConflictCopy(candidate, bytes)
                }
            }
            return
        }

        val meta = E2eeEngine.decryptMeta(pathKey, vaultId, change.fileId, change.encryptedMeta)
        val remoteContent = downloadAndDecrypt(change, meta)
        // Remote rename: the tracked local file still lives at oldPath. A
        // clean old file is simply removed once the new path is written
        // (move semantics, watcher suppressed); only a dirty old file goes
        // through conflict handling, reading its content from the old path.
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
            val localContent = when {
                trackedDirty && oldPath != null ->
                    fileFor(oldPath).takeIf { it.exists() && it.isFile }?.readBytes()
                target.exists() && target.isFile -> target.readBytes()
                else -> null
            }
            // A different tracked file displaced at the destination (when
            // the conflict content came from the old path) is preserved too.
            val displacedContent = if (otherTrackedAtPath && trackedDirty && oldPath != null &&
                target.exists() && target.isFile
            ) {
                target.readBytes()
            } else {
                null
            }
            val base = existingById?.baseContentEncrypted?.let {
                try {
                    E2eeEngine.decryptBaseSnapshot(contentKey, vaultId, change.fileId, it)
                } catch (_: Exception) {
                    null
                }
            }
            writeAtomic(normalizedPath, target, remoteContent)
            val newState = buildRemoteState(change, normalizedPath, meta, remoteContent)
            dao.upsertState(newState)
            if (localContent != null) {
                resolveConflictContent(normalizedPath, change.fileId, localContent, remoteContent, base)
            }
            if (oldPath != null) {
                val oldFile = fileFor(oldPath)
                if (oldFile.exists()) {
                    suppress(oldPath)
                    oldFile.delete()
                }
            }
            if (displacedContent != null && !displacedContent.contentEquals(remoteContent)) {
                saveConflictCopy(normalizedPath, displacedContent)
            }
            return
        }

        var pendingConflictLocal: ByteArray? = null
        if (untrackedCollision) {
            val existingBytes = target.readBytes()
            if (!existingBytes.contentEquals(remoteContent)) {
                pendingConflictLocal = existingBytes
            }
        }

        // Write the decrypted remote file atomically and suppress watcher echo for 500ms.
        writeAtomic(normalizedPath, target, remoteContent)
        if (oldPath != null) {
            val oldFile = fileFor(oldPath)
            if (oldFile.exists()) {
                suppress(oldPath)
                oldFile.delete()
            }
        }
        val newState = buildRemoteState(change, normalizedPath, meta, remoteContent)
        dao.upsertState(newState)
        onEvent("downloaded:$normalizedPath")

        if (pendingConflictLocal != null) {
            saveConflictCopy(normalizedPath, pendingConflictLocal)
        }
    }

    private fun buildRemoteState(
        change: ChangeItem,
        normalizedPath: String,
        meta: EncryptedMetaPlain,
        content: ByteArray
    ): LocalSyncState {
        val target = fileFor(normalizedPath)
        val chunkCount = change.chunks.size
        val plainHashes = meta.chunkPlainHashes
        val refs = change.chunks.mapIndexed { index, cipherHash ->
            ChunkRef(cipherHash, plainHashes.getOrElse(index) { "" })
        }
        val baseSnapshot = if (content.size <= 512 * 1024 && ThreeWayMerge.isProbablyText(content)) {
            E2eeEngine.encryptBaseSnapshot(contentKey, vaultId, change.fileId, content)
        } else {
            null
        }
        return LocalSyncState(
            fileId = change.fileId,
            vaultId = vaultId,
            path = normalizedPath,
            revision = change.revision,
            versionId = change.versionId,
            encryptedPath = change.encryptedPath,
            encryptedMeta = change.encryptedMeta,
            ciphertextBytes = change.ciphertextBytes,
            localMtimeMs = if (target.exists()) target.lastModified() else meta.clientMtimeMs,
            localSizeBytes = content.size.toLong(),
            wholePlainSha256 = com.rsync.shared.crypto.Digest.sha256Hex(content),
            chunksJson = encodeChunks(refs),
            isDeleted = false,
            baseContentEncrypted = baseSnapshot,
            updatedAt = nowMillis()
        )
    }

    private suspend fun downloadAndDecrypt(change: ChangeItem, meta: EncryptedMetaPlain): ByteArray {
        if (change.chunks.isEmpty()) return ByteArray(0)
        val output = java.io.ByteArrayOutputStream()
        val cache = mutableMapOf<String, ByteArray>()
        for ((index, hash) in change.chunks.withIndex()) {
            val wire = cache.getOrPut(hash) {
                api.downloadBlob(vaultId, hash)
            }
            val actualHash = com.rsync.shared.crypto.Digest.sha256Hex(wire)
            if (actualHash != hash) {
                throw IllegalStateException("blob hash mismatch for $hash")
            }
            val plain = E2eeEngine.decryptChunk(contentKey, vaultId, change.fileId, index, wire)
            val expectedPlain = meta.chunkPlainHashes.getOrNull(index)
            if (expectedPlain != null && com.rsync.shared.crypto.Digest.sha256Hex(plain) != expectedPlain) {
                throw IllegalStateException("chunk plaintext hash mismatch at index $index")
            }
            output.write(plain)
        }
        return output.toByteArray()
    }

    // -----------------------------------------------------------------------
    // Filesystem helpers
    // -----------------------------------------------------------------------

    private fun writeRawFile(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
    }

    private fun writeAtomic(normalizedPath: String, target: File, bytes: ByteArray) {
        suppress(normalizedPath)
        target.parentFile?.mkdirs()
        tmpDir.mkdirs()
        val temp = File(tmpDir, "tmp-${newFileId()}")
        temp.writeBytes(bytes)
        try {
            Files.move(
                temp.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                target.writeBytes(bytes)
                temp.delete()
            }
        }
    }
}
