package com.rsync.shared.sync

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.EncryptedMetaPlain
import com.rsync.shared.protocol.ChangeItem

/** Wire overhead per chunk: 1 version byte + 24 nonce + 16 Poly1305 tag. */
internal const val CHUNK_WIRE_OVERHEAD_BYTES = 41

/**
 * Download integrity gate, checked before any blob is fetched and again
 * per chunk while streaming to disk. A change that fails here is
 * rejected wholesale: nothing is written to the target path and no
 * state is recorded (the pull loop then treats it as a poison change
 * and skips it instead of wedging on it forever).
 *
 * Rules: chunk count equals the number of plaintext hashes in the
 * (encrypted, authenticated) meta; the count also matches
 * ceil(plainSizeBytes / CHUNK_SIZE); every plaintext hash is present
 * and well-formed. Per-chunk length/hash checks happen in
 * [SyncEngine.downloadToTempFile].
 */
internal fun validateDownloadMeta(change: ChangeItem, meta: EncryptedMetaPlain) {
    if (meta.plainSizeBytes < 0) {
        throw IllegalStateException("negative plainSizeBytes ${meta.plainSizeBytes} for ${change.fileId}")
    }
    val chunks = change.chunks
        ?: throw IllegalStateException("purged snapshot (null chunks) for ${change.fileId}")
    if (chunks.size != meta.chunkPlainHashes.size) {
        throw IllegalStateException(
            "chunk count ${chunks.size} != chunkPlainHashes ${meta.chunkPlainHashes.size} " +
                "for ${change.fileId}"
        )
    }
    val expectedChunks = if (meta.plainSizeBytes == 0L) {
        0
    } else {
        ((meta.plainSizeBytes + E2eeEngine.CHUNK_SIZE - 1) / E2eeEngine.CHUNK_SIZE).toInt()
    }
    if (chunks.size != expectedChunks) {
        throw IllegalStateException(
            "chunk count ${chunks.size} != expected $expectedChunks " +
                "for plainSizeBytes=${meta.plainSizeBytes} file=${change.fileId}"
        )
    }
    for ((index, hash) in meta.chunkPlainHashes.withIndex()) {
        if (!isSha256Hex(hash)) {
            throw IllegalStateException("missing/invalid chunk plaintext hash at index $index for ${change.fileId}")
        }
    }
    for ((index, hash) in chunks.withIndex()) {
        if (!isSha256Hex(hash)) {
            throw IllegalStateException("missing/invalid chunk ciphertext hash at index $index for ${change.fileId}")
        }
    }
}

internal fun isSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

/** Expected plaintext length of chunk [index] in a file of [plainSizeBytes]. */
internal fun expectedChunkPlainSize(plainSizeBytes: Long, index: Int): Int {
    val remaining = plainSizeBytes - index.toLong() * E2eeEngine.CHUNK_SIZE
    return remaining.coerceIn(0L, E2eeEngine.CHUNK_SIZE.toLong()).toInt()
}

/**
 * Server hard limit for the `encrypted_meta` field (protocol section
 * 1.4): 65,536 chars. The meta plaintext JSON carries one 64-char hex
 * hash per 2 MiB chunk, so this caps a single file at ~731 chunks
 * (~1.43 GiB) no matter what the chunk-reference limit (65,536 per
 * mutation) would otherwise allow. Files past the cap can never
 * commit; they must be rejected locally before hashing/uploading
 * chunks for a commit the server is guaranteed to refuse.
 */
internal const val MAX_ENCRYPTED_META_CHARS = 65_536

/** Number of 2 MiB chunks a file of [plainSizeBytes] splits into. */
internal fun chunkCountForSize(plainSizeBytes: Long): Long =
    if (plainSizeBytes <= 0L) {
        0L
    } else {
        (plainSizeBytes + E2eeEngine.CHUNK_SIZE - 1L) / E2eeEngine.CHUNK_SIZE
    }

/**
 * Exact length (chars) of the wire `encrypted_meta` for a meta with
 * [chunkCount] chunk hashes: plaintext JSON
 * `{"client_mtime_ms":<digits>,"plain_size_bytes":<digits>,"chunk_plain_hashes":["<64 hex>",...]}`
 * (64 chars of template + 67 chars per hash including quotes/comma),
 * wrapped in the 41-byte AEAD envelope (version + nonce + tag) and
 * base64url-encoded without padding.
 */
internal fun encryptedMetaChars(
    chunkCount: Long,
    clientMtimeMs: Long,
    plainSizeBytes: Long
): Long {
    val templateChars = 64L
    val digits = clientMtimeMs.toString().length + plainSizeBytes.toString().length
    val hashChars = if (chunkCount <= 0L) 0L else chunkCount * 67L - 1L
    val plainBytes = templateChars + digits + hashChars
    val envelopeBytes = plainBytes + CHUNK_WIRE_OVERHEAD_BYTES
    val padding = (3L - envelopeBytes % 3L) % 3L
    return (envelopeBytes + 2L) / 3L * 4L - padding
}

/** True when a file of [plainSizeBytes] can never commit under the meta cap. */
internal fun exceedsEncryptedMetaLimit(plainSizeBytes: Long, clientMtimeMs: Long): Boolean =
    encryptedMetaChars(chunkCountForSize(plainSizeBytes), clientMtimeMs, plainSizeBytes) >
        MAX_ENCRYPTED_META_CHARS

