package com.rsync.shared.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale

/**
 * Stateless SAF / mirror stream and filesystem helpers for [AndroidSafBridge].
 */
internal object SafTransferHelpers {
    fun safDirHasChildren(context: Context, treeUri: Uri, docId: String): Boolean {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val cursor = context.contentResolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            null, null, null
        ) ?: return true // cannot prove empty: refuse to delete
        return cursor.use { it.moveToFirst() }
    }

    fun checkNoSymlinkAncestors(mirrorDir: File, path: String) {
        val segments = path.split('/')
        var current = mirrorDir
        for (segment in segments.dropLast(1)) {
            current = File(current, segment)
            if (Files.isSymbolicLink(current.toPath())) {
                throw BridgeAbort("mirror_symlink_ancestor:$path")
            }
        }
    }

    fun mimeForName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty() || ext == name.lowercase(Locale.US)) {
            return "application/octet-stream"
        }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    fun copyStream(input: InputStream, out: OutputStream, digest: MessageDigest) {
        val buffer = ByteArray(SAF_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) {
                digest.update(buffer, 0, read)
                out.write(buffer, 0, read)
            }
        }
        out.flush()
    }

    fun copyStreamTee(
        input: InputStream,
        outA: OutputStream,
        outB: OutputStream,
        digest: MessageDigest
    ) {
        val buffer = ByteArray(SAF_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) {
                digest.update(buffer, 0, read)
                outA.write(buffer, 0, read)
                outB.write(buffer, 0, read)
            }
        }
        outA.flush()
        outB.flush()
    }
}
