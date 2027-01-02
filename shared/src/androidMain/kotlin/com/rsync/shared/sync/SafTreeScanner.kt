package com.rsync.shared.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.text.Normalizer

internal const val SAF_BUFFER_SIZE = 64 * 1024
internal const val SAF_MAX_DEPTH = 64
internal const val SAF_MAX_ENTRIES = 200_000
internal const val SAF_TEMP_PREFIX = ".rsync-bridge-tmp-"

internal class BridgeAbort(message: String) : Exception(message)

internal data class SafNode(
    val docId: String,
    val uri: Uri,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedMs: Long
)

/**
 * Recursive SAF + mirror directory scanning and metadata-gated SHA-256
 * hashing for [AndroidSafBridge].
 */
internal class SafTreeScanner(
    private val treeUri: Uri,
    private val mirrorDir: File
) {
    /**
     * Recursive SAF listing via DocumentsContract children cursors
     * (DocumentFile.listFiles() issues a query per child attribute and
     * is far slower). Any provider error aborts the round: a partial
     * listing must never be mistaken for deletions.
     */
    fun scanSaf(context: Context): MutableMap<String, SafNode> {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val nodes = mutableMapOf<String, SafNode>()
        val visitedDocIds = mutableSetOf(rootDocId)
        // Stack of (docId, relative dir path, depth).
        val stack = ArrayDeque<Triple<String, String, Int>>()
        stack.addLast(Triple(rootDocId, "", 0))
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        while (stack.isNotEmpty()) {
            val (parentDocId, parentPath, depth) = stack.removeLast()
            if (depth > SAF_MAX_DEPTH) throw BridgeAbort("tree_too_deep")
            val childrenUri =
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val cursor = try {
                resolver.query(childrenUri, projection, null, null, null)
            } catch (e: SecurityException) {
                throw e
            } catch (e: Exception) {
                throw BridgeAbort("scan_failed:${e.javaClass.simpleName}")
            } ?: throw BridgeAbort("scan_failed:null_cursor")
            cursor.use {
                val idIdx = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val msIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (it.moveToNext()) {
                    val docId = it.getString(idIdx) ?: continue
                    val rawName = it.getString(nameIdx) ?: continue
                    val name = normalizeSegment(rawName) ?: continue
                    if (SyncPathFilter.isIgnoredSegment(name, isRootSegment = parentPath.isEmpty())) continue
                    val path = if (parentPath.isEmpty()) name else "$parentPath/$name"
                    if (nodes.containsKey(path)) continue // NFC collision: first wins
                    if (!visitedDocIds.add(docId)) continue // provider cycle guard
                    if (nodes.size >= SAF_MAX_ENTRIES) throw BridgeAbort("tree_too_large")
                    val mime = it.getString(mimeIdx)
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (sizeIdx >= 0 && !it.isNull(sizeIdx)) it.getLong(sizeIdx) else 0L
                    val ms = if (msIdx >= 0 && !it.isNull(msIdx)) it.getLong(msIdx) else 0L
                    nodes[path] = SafNode(
                        docId = docId,
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                        isDirectory = isDir,
                        size = size,
                        modifiedMs = ms
                    )
                    if (isDir) stack.addLast(Triple(docId, path, depth + 1))
                }
            }
        }
        return nodes
    }

    /**
     * Mirror listing. Skips engine-internal root dirs, bridge temps and
     * symlinks (never followed, matching the engine's policy).
     */
    fun scanMirror(): Map<String, File> {
        if (!mirrorDir.exists()) {
            // The integrator owns creating the mirror; if it vanished
            // we recreate it empty and let the mass-delete guard /
            // planner decide (state baseline protects the SAF side).
            mirrorDir.mkdirs()
        }
        if (!mirrorDir.isDirectory) throw BridgeAbort("mirror_not_directory")
        val result = mutableMapOf<String, File>()
        val stack = ArrayDeque<Pair<File, String>>()
        stack.addLast(mirrorDir to "")
        while (stack.isNotEmpty()) {
            val (dir, dirPath) = stack.removeLast()
            val children = dir.listFiles()
                ?: throw BridgeAbort("mirror_scan_failed")
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                val name = normalizeSegment(child.name) ?: continue
                if (SyncPathFilter.isIgnoredSegment(name, isRootSegment = dirPath.isEmpty())) continue
                if (name.startsWith(SAF_TEMP_PREFIX)) continue
                val path = if (dirPath.isEmpty()) name else "$dirPath/$name"
                if (result.containsKey(path)) continue
                if (result.size >= SAF_MAX_ENTRIES) throw BridgeAbort("tree_too_large")
                result[path] = child
                if (child.isDirectory) {
                    if (path.count { it == '/' } + 1 > SAF_MAX_DEPTH) {
                        throw BridgeAbort("tree_too_deep")
                    }
                    stack.addLast(child to path)
                }
            }
        }
        return result
    }

    /** NFC-normalize one path segment; reject anything unsafe. */
    fun normalizeSegment(raw: String): String? {
        if (raw.isEmpty() || raw == "." || raw == "..") return null
        if (raw.contains('/') || raw.contains('\\') || raw.contains('\u0000')) return null
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
        if (normalized.isEmpty() || normalized == "." || normalized == "..") return null
        return normalized
    }

    // ------------------------------------------------------------------
    // Hashing (skipped when size+mtime still match the baseline)
    // ------------------------------------------------------------------

    fun hashSafIfNeeded(
        context: Context,
        path: String,
        node: SafNode,
        state: Map<String, BridgeStateEntry>
    ): String? {
        val st = state[path]?.takeIf { it.hash.isNotEmpty() }
        if (st != null && node.size == st.safSize &&
            node.modifiedMs > 0 && node.modifiedMs == st.safModifiedMs
        ) {
            return null // planner treats null+matching metadata as unchanged
        }
        val hash = try {
            val input = context.contentResolver.openInputStream(node.uri)
                ?: throw BridgeAbort("saf_open_failed:$path")
            input.use { hashStream(it) }
        } catch (e: BridgeAbort) {
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            throw BridgeAbort("saf_hash_failed:$path")
        }
        // Guard against the document changing while we hashed it.
        val after = statSaf(context, node.uri)
        // Providers may report size 0/null for "unknown"; only a
        // disagreement between two known sizes proves a mid-hash change.
        if (after != null && ((after.first > 0 && node.size > 0 && after.first != node.size) ||
                (node.modifiedMs > 0 && after.second > 0 && after.second != node.modifiedMs))
        ) {
            throw BridgeAbort("changed_during_scan:$path")
        }
        return hash
    }

    fun hashMirrorIfNeeded(
        path: String,
        file: File,
        state: Map<String, BridgeStateEntry>
    ): String? {
        val st = state[path]?.takeIf { it.hash.isNotEmpty() }
        val sizeBefore = file.length()
        val msBefore = file.lastModified()
        if (st != null && sizeBefore == st.mirrorSize &&
            msBefore > 0 && msBefore == st.mirrorModifiedMs
        ) {
            return null
        }
        val hash = try {
            FileInputStream(file).use { hashStream(it) }
        } catch (e: Exception) {
            throw BridgeAbort("mirror_hash_failed:$path")
        }
        if (file.length() != sizeBefore || file.lastModified() != msBefore) {
            throw BridgeAbort("changed_during_scan:$path")
        }
        return hash
    }

    private fun hashStream(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(SAF_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) digest.update(buffer, 0, read)
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }

    /** (size, modifiedMs) for one SAF document, or null if unqueryable. */
    fun statSaf(context: Context, uri: Uri): Pair<Long, Long>? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                ),
                null, null, null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val size = if (cursor.isNull(0)) 0L else cursor.getLong(0)
                val ms = if (cursor.isNull(1)) 0L else cursor.getLong(1)
                size to ms
            }
        } catch (_: Exception) {
            null
        }
    }
}
