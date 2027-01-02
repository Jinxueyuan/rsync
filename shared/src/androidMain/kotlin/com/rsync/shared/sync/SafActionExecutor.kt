package com.rsync.shared.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

internal class SafRound(
    val safEntries: Map<String, BridgeEntry>,
    val mirrorEntries: Map<String, BridgeEntry>,
    val safNodes: MutableMap<String, SafNode>,
    val mirrorFiles: Map<String, File>,
    val actions: List<BridgeAction>
)

internal class SafExecResult(
    val applied: Int,
    val failures: Int,
    val stateDirty: Boolean
)

/**
 * Executes planned [BridgeAction] items, temp-document crash recovery/cleanup,
 * streaming SAF <-> mirror copies, conflict copies, and SAF directory creation
 * on behalf of [AndroidSafBridge].
 */
internal class SafActionExecutor(
    private val treeUri: Uri,
    private val mirrorDir: File,
    private val scanner: SafTreeScanner,
    private val isRunning: () -> Boolean,
    private val onPermissionLost: () -> Unit,
    private val onEvent: (String) -> Unit
) {
    fun cleanupMirrorTemps() {
        try {
            val tmpDir = File(mirrorDir, ".sync-tmp")
            tmpDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith(SAF_TEMP_PREFIX)) file.delete()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * SAF temp documents left by a crash: if the encoded target is missing in
     * the same directory, finish the rename now before planning so the gap is
     * not misread as a deletion. Otherwise delete the stale temp.
     */
    fun recoverOrCleanSafTemps(
        context: Context,
        safNodes: MutableMap<String, SafNode>
    ) {
        val temps = safNodes.entries.filter {
            !it.value.isDirectory && it.key.substringAfterLast('/').startsWith(SAF_TEMP_PREFIX)
        }
        for ((tempPath, node) in temps) {
            safNodes.remove(tempPath)
            val dir = tempPath.substringBeforeLast('/', "")
            val tempName = tempPath.substringAfterLast('/')
            val targetName = parseSafTempTargetName(tempName, SAF_TEMP_PREFIX) {
                scanner.normalizeSegment(it)
            }
            val targetPath = when {
                targetName == null -> null
                dir.isEmpty() -> targetName
                else -> "$dir/$targetName"
            }
            var recovered = false
            if (targetPath != null && !safNodes.containsKey(targetPath) && targetName != null) {
                try {
                    val newUri = DocumentsContract.renameDocument(
                        context.contentResolver, node.uri, targetName
                    )
                    if (newUri != null) {
                        val stat = scanner.statSaf(context, newUri)
                        safNodes[targetPath] = SafNode(
                            docId = DocumentsContract.getDocumentId(newUri),
                            uri = newUri,
                            isDirectory = false,
                            size = stat?.first ?: node.size,
                            modifiedMs = stat?.second ?: node.modifiedMs
                        )
                        recovered = true
                    }
                } catch (_: Exception) {
                }
            }
            if (!recovered) {
                try {
                    DocumentsContract.deleteDocument(context.contentResolver, node.uri)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun execute(
        context: Context,
        round: SafRound,
        state: MutableMap<String, BridgeStateEntry>
    ): SafExecResult {
        var applied = 0
        var failures = 0
        var stateDirty = false
        for (action in round.actions) {
            if (!isRunning()) break
            try {
                val changed = executeAction(context, round, state, action)
                applied++
                if (changed) stateDirty = true
                if (action is BridgeAction.ConflictKeepMirrorSaveSafCopy) {
                    onEvent("saf_conflict:${action.path}")
                }
            } catch (_: SecurityException) {
                failures++
                onPermissionLost()
                break
            } catch (_: Exception) {
                failures++
                onEvent("saf_unavailable:action_failed:${action.path}")
            }
        }
        return SafExecResult(applied, failures, stateDirty)
    }

    private fun executeAction(
        context: Context,
        round: SafRound,
        state: MutableMap<String, BridgeStateEntry>,
        action: BridgeAction
    ): Boolean {
        return when (action) {
            is BridgeAction.CopySafToMirror -> {
                copySafToMirror(context, round, state, action.path)
                true
            }
            is BridgeAction.CopyMirrorToSaf -> {
                copyMirrorToSaf(context, round, state, action.path)
                true
            }
            is BridgeAction.ConflictKeepMirrorSaveSafCopy -> {
                resolveConflict(context, round, state, action.path)
                true
            }
            is BridgeAction.DeleteMirror -> {
                val file = mirrorFileFor(action.path)
                SafTransferHelpers.checkNoSymlinkAncestors(mirrorDir, action.path)
                if (file.exists() && (file.isDirectory || !file.delete())) {
                    throw BridgeAbort("delete_mirror_failed:${action.path}")
                }
                state.remove(action.path) != null
            }
            is BridgeAction.DeleteSaf -> {
                val node = round.safNodes[action.path]
                if (node != null) {
                    if (!DocumentsContract.deleteDocument(context.contentResolver, node.uri)) {
                        throw BridgeAbort("delete_saf_failed:${action.path}")
                    }
                    round.safNodes.remove(action.path)
                }
                state.remove(action.path) != null
            }
            is BridgeAction.MkdirMirror -> {
                SafTransferHelpers.checkNoSymlinkAncestors(mirrorDir, action.path)
                val dir = mirrorFileFor(action.path)
                if (dir.exists() && !dir.isDirectory) {
                    throw BridgeAbort("mkdir_mirror_blocked:${action.path}")
                }
                if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                    throw BridgeAbort("mkdir_mirror_failed:${action.path}")
                }
                recordDirMarker(state, action.path)
            }
            is BridgeAction.MkdirSaf -> {
                ensureSafDir(context, round, action.path)
                recordDirMarker(state, action.path)
            }
            is BridgeAction.RemoveDirMirror -> {
                val dir = mirrorFileFor(action.path)
                if (dir.exists() && (!dir.isDirectory || !dir.delete())) {
                    throw BridgeAbort("remove_dir_mirror_failed:${action.path}")
                }
                state.remove(action.path) != null
            }
            is BridgeAction.RemoveDirSaf -> {
                val node = round.safNodes[action.path]
                if (node != null) {
                    if (SafTransferHelpers.safDirHasChildren(context, treeUri, node.docId)) {
                        throw BridgeAbort("remove_dir_saf_not_empty:${action.path}")
                    }
                    if (!DocumentsContract.deleteDocument(context.contentResolver, node.uri)) {
                        throw BridgeAbort("remove_dir_saf_failed:${action.path}")
                    }
                    round.safNodes.remove(action.path)
                }
                state.remove(action.path) != null
            }
            is BridgeAction.AdoptState -> {
                if (action.hash.isEmpty()) {
                    recordDirMarker(state, action.path)
                } else {
                    val saf = round.safEntries[action.path]
                    val mirror = round.mirrorEntries[action.path]
                    if (saf == null || mirror == null) {
                        false
                    } else {
                        state[action.path] = BridgeStateEntry(
                            hash = action.hash,
                            safSize = saf.size,
                            safModifiedMs = saf.modifiedMs,
                            mirrorSize = mirror.size,
                            mirrorModifiedMs = mirror.modifiedMs
                        )
                        true
                    }
                }
            }
            is BridgeAction.ForgetState -> state.remove(action.path) != null
        }
    }

    private fun recordDirMarker(
        state: MutableMap<String, BridgeStateEntry>,
        path: String
    ): Boolean {
        val existing = state[path]
        if (existing != null && existing.hash.isEmpty()) return false
        state[path] = BridgeStateEntry("", 0, 0, 0, 0)
        return true
    }

    private fun copySafToMirror(
        context: Context,
        round: SafRound,
        state: MutableMap<String, BridgeStateEntry>,
        path: String
    ) {
        val node = round.safNodes[path] ?: throw BridgeAbort("saf_source_missing:$path")
        val expectedHash = round.safEntries[path]?.hash
        SafTransferHelpers.checkNoSymlinkAncestors(mirrorDir, path)
        val target = mirrorFileFor(path)
        target.parentFile?.mkdirs()
        if (target.exists() && target.isDirectory) {
            throw BridgeAbort("mirror_target_is_dir:$path")
        }
        val tmpDir = File(mirrorDir, ".sync-tmp").apply { mkdirs() }
        val tmp = File(tmpDir, SAF_TEMP_PREFIX + UUID.randomUUID())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = context.contentResolver.openInputStream(node.uri)
                ?: throw BridgeAbort("saf_open_failed:$path")
            input.use { stream ->
                FileOutputStream(tmp).use { out ->
                    SafTransferHelpers.copyStream(stream, out, digest)
                    out.fd.sync()
                }
            }
            val hash = digest.digest().toHex()
            if (expectedHash != null && hash != expectedHash) {
                throw BridgeAbort("source_changed_during_copy:$path")
            }
            try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            if (node.modifiedMs > 0) target.setLastModified(node.modifiedMs)
            SyncFileIo.fsyncDir(target.parentFile)
            state[path] = BridgeStateEntry(
                hash = hash,
                safSize = node.size,
                safModifiedMs = node.modifiedMs,
                mirrorSize = target.length(),
                mirrorModifiedMs = target.lastModified()
            )
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun copyMirrorToSaf(
        context: Context,
        round: SafRound,
        state: MutableMap<String, BridgeStateEntry>,
        path: String
    ) {
        val source = round.mirrorFiles[path] ?: mirrorFileFor(path)
        if (!source.isFile) throw BridgeAbort("mirror_source_missing:$path")
        val expectedHash = round.mirrorEntries[path]?.hash
        val hash = writeMirrorFileToSaf(context, round, path, source, expectedHash)
        val node = round.safNodes[path]
        state[path] = BridgeStateEntry(
            hash = hash,
            safSize = node?.size ?: source.length(),
            safModifiedMs = node?.modifiedMs ?: 0,
            mirrorSize = source.length(),
            mirrorModifiedMs = source.lastModified()
        )
    }

    private fun writeMirrorFileToSaf(
        context: Context,
        round: SafRound,
        path: String,
        source: File,
        expectedHash: String?
    ): String {
        val resolver = context.contentResolver
        val parentPath = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val parentDocId = ensureSafDir(context, round, parentPath)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val mime = SafTransferHelpers.mimeForName(name)
        val tempName = SAF_TEMP_PREFIX + UUID.randomUUID() + "-" + name
        val tempUri = DocumentsContract.createDocument(resolver, parentUri, mime, tempName)
            ?: throw BridgeAbort("saf_create_temp_failed:$path")
        var hash: String
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val out = resolver.openOutputStream(tempUri, "wt")
                ?: throw BridgeAbort("saf_open_temp_failed:$path")
            out.use { stream ->
                FileInputStream(source).use { input ->
                    SafTransferHelpers.copyStream(input, stream, digest)
                }
            }
            hash = digest.digest().toHex()
            if (expectedHash != null && hash != expectedHash) {
                throw BridgeAbort("source_changed_during_copy:$path")
            }
        } catch (e: Exception) {
            try {
                DocumentsContract.deleteDocument(resolver, tempUri)
            } catch (_: Exception) {
            }
            throw e
        }

        val existing = round.safNodes[path]
        if (existing != null && !existing.isDirectory) {
            DocumentsContract.deleteDocument(resolver, existing.uri)
            round.safNodes.remove(path)
        }
        val renamedUri = try {
            DocumentsContract.renameDocument(resolver, tempUri, name)
        } catch (_: Exception) {
            null
        }
        if (renamedUri != null) {
            val stat = scanner.statSaf(context, renamedUri)
            round.safNodes[path] = SafNode(
                docId = DocumentsContract.getDocumentId(renamedUri),
                uri = renamedUri,
                isDirectory = false,
                size = stat?.first ?: source.length(),
                modifiedMs = stat?.second ?: 0
            )
            return hash
        }

        onEvent("saf_unavailable:rename_fallback:$path")
        try {
            val targetUri = DocumentsContract.createDocument(resolver, parentUri, mime, name)
                ?: throw BridgeAbort("saf_create_failed:$path")
            val digest = MessageDigest.getInstance("SHA-256")
            val out = resolver.openOutputStream(targetUri, "wt")
                ?: throw BridgeAbort("saf_open_failed:$path")
            out.use { stream ->
                FileInputStream(source).use { input ->
                    SafTransferHelpers.copyStream(input, stream, digest)
                }
            }
            hash = digest.digest().toHex()
            if (expectedHash != null && hash != expectedHash) {
                throw BridgeAbort("source_changed_during_copy:$path")
            }
            val stat = scanner.statSaf(context, targetUri)
            round.safNodes[path] = SafNode(
                docId = DocumentsContract.getDocumentId(targetUri),
                uri = targetUri,
                isDirectory = false,
                size = stat?.first ?: source.length(),
                modifiedMs = stat?.second ?: 0
            )
            return hash
        } finally {
            try {
                DocumentsContract.deleteDocument(resolver, tempUri)
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveConflict(
        context: Context,
        round: SafRound,
        state: MutableMap<String, BridgeStateEntry>,
        path: String
    ) {
        val safNode = round.safNodes[path]
            ?: throw BridgeAbort("conflict_saf_missing:$path")
        val mirrorSource = round.mirrorFiles[path] ?: mirrorFileFor(path)
        if (!mirrorSource.isFile) throw BridgeAbort("conflict_mirror_missing:$path")
        val expectedSafHash = round.safEntries[path]?.hash

        val conflictPath = conflictPathFor(path, round, state)
        val conflictDir = conflictPath.substringBeforeLast('/', "")
        val conflictName = conflictPath.substringAfterLast('/')

        val parentDocId = ensureSafDir(context, round, conflictDir)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val conflictUri = DocumentsContract.createDocument(
            context.contentResolver, parentUri, SafTransferHelpers.mimeForName(conflictName), conflictName
        ) ?: throw BridgeAbort("conflict_create_failed:$path")
        SafTransferHelpers.checkNoSymlinkAncestors(mirrorDir, conflictPath)
        val mirrorConflict = mirrorFileFor(conflictPath)
        mirrorConflict.parentFile?.mkdirs()
        val tmpDir = File(mirrorDir, ".sync-tmp").apply { mkdirs() }
        val tmp = File(tmpDir, SAF_TEMP_PREFIX + UUID.randomUUID())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = context.contentResolver.openInputStream(safNode.uri)
                ?: throw BridgeAbort("saf_open_failed:$path")
            val safOut = context.contentResolver.openOutputStream(conflictUri, "wt")
                ?: throw BridgeAbort("conflict_open_failed:$path")
            input.use { stream ->
                safOut.use { safStream ->
                    FileOutputStream(tmp).use { mirrorStream ->
                        SafTransferHelpers.copyStreamTee(stream, safStream, mirrorStream, digest)
                        mirrorStream.fd.sync()
                    }
                }
            }
            val conflictHash = digest.digest().toHex()
            if (expectedSafHash != null && conflictHash != expectedSafHash) {
                throw BridgeAbort("source_changed_during_copy:$path")
            }
            try {
                Files.move(
                    tmp.toPath(), mirrorConflict.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(), mirrorConflict.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            SyncFileIo.fsyncDir(mirrorConflict.parentFile)
            val stat = scanner.statSaf(context, conflictUri)
            round.safNodes[conflictPath] = SafNode(
                docId = DocumentsContract.getDocumentId(conflictUri),
                uri = conflictUri,
                isDirectory = false,
                size = stat?.first ?: mirrorConflict.length(),
                modifiedMs = stat?.second ?: 0
            )
            state[conflictPath] = BridgeStateEntry(
                hash = conflictHash,
                safSize = stat?.first ?: mirrorConflict.length(),
                safModifiedMs = stat?.second ?: 0,
                mirrorSize = mirrorConflict.length(),
                mirrorModifiedMs = mirrorConflict.lastModified()
            )
        } catch (e: Exception) {
            try {
                DocumentsContract.deleteDocument(context.contentResolver, conflictUri)
            } catch (_: Exception) {
            }
            if (mirrorConflict.exists()) mirrorConflict.delete()
            state.remove(conflictPath)
            round.safNodes.remove(conflictPath)
            throw e
        } finally {
            if (tmp.exists()) tmp.delete()
        }

        copyMirrorToSaf(context, round, state, path)
    }

    private fun conflictPathFor(
        path: String,
        round: SafRound,
        state: Map<String, BridgeStateEntry>
    ): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return buildSafConflictPath(path, stamp) { candidate ->
            round.safNodes.containsKey(candidate) ||
                round.mirrorEntries.containsKey(candidate) ||
                state.containsKey(candidate) ||
                mirrorFileFor(candidate).exists()
        }
    }

    private fun ensureSafDir(context: Context, round: SafRound, dirPath: String): String {
        if (dirPath.isEmpty()) return DocumentsContract.getTreeDocumentId(treeUri)
        val existing = round.safNodes[dirPath]
        if (existing != null) {
            if (!existing.isDirectory) throw BridgeAbort("saf_dir_blocked:$dirPath")
            return existing.docId
        }
        val parentPath = dirPath.substringBeforeLast('/', "")
        val name = dirPath.substringAfterLast('/')
        val parentDocId = ensureSafDir(context, round, parentPath)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val uri = DocumentsContract.createDocument(
            context.contentResolver,
            parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            name
        ) ?: throw BridgeAbort("mkdir_saf_failed:$dirPath")
        val docId = DocumentsContract.getDocumentId(uri)
        round.safNodes[dirPath] = SafNode(docId, uri, isDirectory = true, size = 0, modifiedMs = 0)
        return docId
    }

    private fun mirrorFileFor(path: String): File =
        File(mirrorDir, path.replace('/', File.separatorChar))

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
