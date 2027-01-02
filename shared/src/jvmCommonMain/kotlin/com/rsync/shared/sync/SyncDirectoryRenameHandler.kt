package com.rsync.shared.sync

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.db.ChunkRef
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.decodeChunks
import com.rsync.shared.db.encodeChunks
import com.rsync.shared.db.SyncDao
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.protocol.CommitMutation
import com.rsync.shared.protocol.CommitRequest
import kotlinx.coroutines.CancellationException
import java.io.File

internal class DirectoryRenameOutcome(
    val mappedOldPaths: Set<String>,
    val mappedNewPaths: Set<String>
)

/**
 * Coordinates directory-level rename detection and commit, untracked
 * directory content uploads, and directory-subtree deletion for
 * [SyncEngine].
 */
internal class SyncDirectoryRenameHandler(
    private val vaultId: String,
    private val deviceId: String,
    private val rootDir: File,
    private val api: ApiClient,
    private val dao: SyncDao,
    private val pathKey: ByteArray,
    private val pathMacKey: ByteArray,
    private val nowMillis: () -> Long,
    private val isVaultDeleted: () -> Boolean,
    private val apiPaused: () -> Boolean,
    private val uploadsPaused: () -> Boolean,
    private val noteApiError: (Exception) -> Boolean,
    private val servicePendingPull: suspend () -> Unit,
    private val pullAfterCommit: suspend (Long) -> Unit,
    private val fileFor: (String) -> File,
    private val relativePath: (File) -> String,
    private val skipInternal: (String) -> Boolean,
    private val normalizeOrNull: (String) -> String?,
    private val hasSymlinkAncestor: (String) -> Boolean,
    private val canonicalizeOnDisk: (rawPath: String, normalizedPath: String) -> Boolean,
    private val isSuppressed: (String) -> Boolean,
    private val repairMissingBlobs: suspend (File, String, MutableList<ChunkRef>, Set<String>, String) -> Boolean,
    private val upsertLocal: suspend (path: String, forceReencrypt: Boolean) -> Unit,
    private val deleteLocal: suspend (path: String) -> Unit,
    private val onEvent: (String) -> Unit
) {
    suspend fun deleteStatesUnderDirectory(dirPath: String) {
        val prefix = "$dirPath/"
        val victims = dao.stateSummariesForVault(vaultId)
            .filter { !it.isDeleted && it.path.startsWith(prefix) }
        for (victim in victims) {
            if (isVaultDeleted() || apiPaused()) return
            servicePendingPull()
            if (fileFor(victim.path).isFile) continue
            try {
                deleteLocal(victim.path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) return
                onEvent("delete_failed:${victim.path}:${e.message}")
            }
        }
    }

    suspend fun tryDirectoryRenames(
        disappeared: List<DisappearedFile>,
        appearedPaths: Collection<String>
    ): DirectoryRenameOutcome {
        val empty = DirectoryRenameOutcome(emptySet(), emptySet())
        val gone = disappeared
            .filter { !fileFor(it.path).isFile }
            .distinctBy { it.path }
        if (gone.isEmpty()) return empty
        val goneSizes = gone.map { it.sizeBytes }.toSet()
        val goneNames = gone.map { it.path.substringAfterLast('/') }.toSet()
        val appeared = mutableListOf<AppearedFile>()
        for (path in appearedPaths.distinct()) {
            val file = fileFor(path)
            if (!file.isFile || SyncFileIo.isSymlink(file) || hasSymlinkAncestor(path)) continue
            if (file.length() !in goneSizes &&
                path.substringAfterLast('/') !in goneNames
            ) {
                continue
            }
            if (dao.stateForPath(vaultId, path) != null) continue
            val hash = try {
                SyncFileIo.sha256HexStreaming(file)
            } catch (_: Exception) {
                continue
            }
            appeared.add(AppearedFile(path, hash, file.length()))
        }
        val pairs = detectDirectoryRenames(gone, appeared)
        if (pairs.isEmpty()) return empty

        val mappedOld = mutableSetOf<String>()
        val mappedNew = mutableSetOf<String>()
        for (pair in pairs.sortedBy { it.oldPath }) {
            servicePendingPull()
            val state = dao.stateFor(pair.fileId)
            if (state == null || state.isDeleted || state.path != pair.oldPath) continue
            if (!fileFor(pair.newPath).isFile) continue
            if (dao.stateForPath(vaultId, pair.newPath) != null) continue
            val caseVariant = dao.caseVariantStates(vaultId, pair.newPath)
                .firstOrNull { !it.isDeleted && it.fileId != pair.fileId }
            if (caseVariant != null) {
                onEvent("rename_skipped_case_collision:${pair.oldPath} -> ${pair.newPath}")
                continue
            }
            if (!commitRename(state, pair.newPath, invalidateLocalSnapshot = pair.contentChanged)) {
                continue
            }
            mappedOld.add(pair.oldPath)
            mappedNew.add(pair.newPath)
            if (pair.contentChanged) {
                try {
                    upsertLocal(pair.newPath, false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onEvent("rename_upload_failed:${pair.newPath}:${e.message}")
                }
            }
        }
        for ((prefixes, group) in pairs
            .filter { it.oldPath in mappedOld }
            .groupBy { it.oldPrefix to it.newPrefix }
        ) {
            onEvent(
                "directory_renamed:${prefixes.first} -> ${prefixes.second}:files=${group.size}"
            )
        }
        return DirectoryRenameOutcome(mappedOld, mappedNew)
    }

    private suspend fun commitRename(
        state: LocalSyncState,
        newPath: String,
        invalidateLocalSnapshot: Boolean
    ): Boolean {
        val chunks = decodeChunks(state.chunksJson)
        if (state.encryptedMeta.isEmpty() ||
            (state.localSizeBytes > 0 && chunks.isEmpty())
        ) {
            onEvent("rename_skipped_incomplete_state:${state.path} -> $newPath")
            return false
        }
        val encryptedPath = E2eeEngine.encryptPath(pathKey, vaultId, state.fileId, newPath)
        val refs = chunks.toMutableList()
        var response: com.rsync.shared.protocol.CommitResponse? = null
        var repairs = 0
        while (response == null) {
            val mutation = CommitMutation(
                op = "upsert",
                fileId = state.fileId,
                baseRevision = state.revision,
                encryptedPath = encryptedPath,
                pathHash = E2eeEngine.pathHash(pathMacKey, newPath),
                encryptedMeta = state.encryptedMeta,
                ciphertextBytes = state.ciphertextBytes,
                chunks = refs.map { it.cipherHash }
            )
            try {
                response = api.commit(vaultId, CommitRequest(deviceId, listOf(mutation)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                val missing = e.details?.missingBlobs?.toSet().orEmpty()
                val localFile = fileFor(newPath)
                val repaired = e.code == "missing_blobs" && missing.isNotEmpty() &&
                    repairs < MAX_MISSING_BLOB_REPAIRS && localFile.isFile &&
                    try {
                        repairMissingBlobs(localFile, state.fileId, refs, missing, newPath)
                    } catch (repairError: CancellationException) {
                        throw repairError
                    } catch (_: Exception) {
                        false
                    }
                if (repaired) {
                    repairs++
                    continue
                }
                noteApiError(e)
                onEvent("rename_failed:${state.path} -> $newPath:${e.message}")
                return false
            } catch (e: Exception) {
                onEvent("rename_failed:${state.path} -> $newPath:${e.message}")
                return false
            }
        }
        val commitResponse = response
        val result = commitResponse.results.firstOrNull() ?: return false
        dao.upsertStateDedup(
            state.copy(
                path = newPath,
                revision = result.revision,
                versionId = result.versionId,
                encryptedPath = encryptedPath,
                chunksJson = encodeChunks(refs),
                localMtimeMs = if (invalidateLocalSnapshot) 0L else state.localMtimeMs,
                updatedAt = nowMillis()
            )
        )
        onEvent("renamed:${state.path} -> $newPath")
        pullAfterCommit(commitResponse.cursor)
        return true
    }

    suspend fun detectRenamesInBatch(rawPaths: Set<String>) {
        val batchFiles = mutableListOf<String>()
        val batchDirs = mutableListOf<String>()
        val missingPaths = mutableListOf<String>()
        for (raw in rawPaths) {
            val path = normalizeOrNull(raw) ?: continue
            if (skipInternal(path) || isSuppressed(path)) continue
            val rawFile = fileFor(raw.replace('\\', '/'))
            if (SyncFileIo.isSymlink(rawFile) || SyncFileIo.isSymlink(fileFor(path))) continue
            if (rawFile.exists() && !canonicalizeOnDisk(raw.replace('\\', '/'), path)) {
                continue
            }
            val target = fileFor(path)
            when {
                target.isFile -> batchFiles.add(path)
                target.isDirectory -> batchDirs.add(path)
                else -> missingPaths.add(path)
            }
        }
        if (batchFiles.isEmpty() && batchDirs.isEmpty() && missingPaths.isEmpty()) return
        val summaries = dao.stateSummariesForVault(vaultId)
        val statePaths = summaries.map { it.path }.toSet()
        val active = summaries.filter { !it.isDeleted }
        val untrackedBatchFiles = batchFiles.filter { it !in statePaths }
        val hasDeleteHint = missingPaths.any { missing ->
            active.any { it.path == missing || it.path.startsWith("$missing/") }
        }
        if (untrackedBatchFiles.isEmpty() && batchDirs.isEmpty() && !hasDeleteHint) return
        val disappeared = active
            .filter { !fileFor(it.path).isFile }
            .map { DisappearedFile(it.path, it.fileId, it.wholePlainSha256, it.localSizeBytes) }
        if (disappeared.isEmpty()) return
        val appearedPaths = linkedSetOf<String>()
        appearedPaths.addAll(untrackedBatchFiles)
        for (dir in batchDirs) {
            appearedPaths.addAll(collectUntrackedFiles(fileFor(dir), statePaths))
        }
        if (hasDeleteHint) {
            appearedPaths.addAll(collectUntrackedFiles(rootDir, statePaths))
        }
        if (appearedPaths.isEmpty()) return
        tryDirectoryRenames(disappeared, appearedPaths)
    }

    private fun collectUntrackedFiles(dir: File, statePaths: Set<String>): List<String> {
        if (!dir.isDirectory) return emptyList()
        val files = mutableListOf<String>()
        dir.walkTopDown()
            .onEnter { it == dir || !SyncFileIo.isSymlink(it) }
            .forEach { file ->
                if (file.isFile && !SyncFileIo.isSymlink(file)) {
                    val rel = relativePath(file)
                    if (!skipInternal(rel)) {
                        normalizeOrNull(rel)?.let { normalized ->
                            if (normalized !in statePaths && !isSuppressed(normalized) &&
                                canonicalizeOnDisk(rel, normalized)
                            ) {
                                files.add(normalized)
                            }
                        }
                    }
                }
            }
        return files
    }

    suspend fun uploadDirectoryContents(dirPath: String) {
        val dir = fileFor(dirPath)
        val files = mutableListOf<String>()
        dir.walkTopDown()
            .onEnter { it == dir || !SyncFileIo.isSymlink(it) }
            .forEach { file ->
                if (file.isFile && !SyncFileIo.isSymlink(file)) {
                    val rel = relativePath(file)
                    if (!skipInternal(rel)) {
                        normalizeOrNull(rel)?.let { normalized ->
                            if (canonicalizeOnDisk(rel, normalized)) files.add(normalized)
                        }
                    }
                }
            }
        for (path in files) {
            if (isVaultDeleted() || uploadsPaused()) return
            servicePendingPull()
            if (isSuppressed(path)) continue
            try {
                upsertLocal(path, false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) return
                onEvent("upload_failed:$path:${e.message}")
            }
        }
    }

    private companion object {
        const val MAX_MISSING_BLOB_REPAIRS = 2
    }
}
