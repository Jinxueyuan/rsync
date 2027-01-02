package com.rsync.shared.sync

import com.rsync.shared.crypto.E2eeEngine
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Stateless local filesystem and streaming-I/O helpers shared by [SyncEngine].
 */
internal object SyncFileIo {
    private val UNSAFE_VAULT_ID_CHARS = Regex("[^A-Za-z0-9._-]")

    /** Sanitizes [vaultId] for safe use in local state/sentinel filenames. */
    fun sanitizeVaultId(vaultId: String): String =
        vaultId.replace(UNSAFE_VAULT_ID_CHARS, "_").ifEmpty { "vault" }

    fun isSymlink(file: File): Boolean =
        Files.isSymbolicLink(file.toPath())

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun sha256HexStreaming(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Streams [file] in CHUNK_SIZE blocks. Only one plaintext chunk is
     * materialised at a time by the producer; consumers that launch
     * async work per chunk must apply their own backpressure (the
     * upload path acquires a semaphore permit before launching).
     */
    suspend fun streamChunks(file: File, action: suspend (Int, ByteArray) -> Unit) {
        FileInputStream(file).buffered().use { input ->
            var index = 0
            while (true) {
                val buffer = ByteArray(E2eeEngine.CHUNK_SIZE)
                var read = 0
                while (read < buffer.size) {
                    val n = input.read(buffer, read, buffer.size - read)
                    if (n < 0) break
                    read += n
                }
                if (read == 0) break
                action(index++, if (read == buffer.size) buffer else buffer.copyOf(read))
                if (read < buffer.size) break
            }
        }
    }

    fun copyFileStreaming(source: File, dest: File) {
        dest.parentFile?.mkdirs()
        FileInputStream(source).buffered().use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
                output.channel.force(true)
            }
        }
    }

    /** Best-effort fsync of a directory so a rename into it is durable. */
    fun fsyncDir(dir: File?) {
        if (dir == null) return
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Some platforms/filesystems refuse directory fsync; the
            // file itself was already forced before the rename.
        }
    }

    /**
     * Renames a fully-written, fsynced [temp] onto [target] and fsyncs
     * the parent directory, so a crash cannot leave a torn/empty file
     * at the synced path. The copy fallback first deletes [target] so
     * it can never write through a symlink sitting at the target path.
     */
    fun moveIntoPlace(temp: File, target: File, copyFallback: () -> Unit) {
        try {
            Files.move(
                temp.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                if (isSymlink(target)) target.delete()
                copyFallback()
                temp.delete()
            }
        }
        fsyncDir(target.parentFile)
    }
}
