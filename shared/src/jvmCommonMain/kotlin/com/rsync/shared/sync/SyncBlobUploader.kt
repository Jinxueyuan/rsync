package com.rsync.shared.sync

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.db.ChunkRef
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import java.io.File

/**
 * Handles bounded-concurrency chunk uploads with transient conflict /
 * short rate-limit retries and `missing_blobs` GC-repair re-uploads.
 */
internal class SyncBlobUploader(
    private val vaultId: String,
    private val contentKey: ByteArray,
    private val api: ApiClient,
    private val uploadSemaphore: Semaphore,
    private val onEvent: (String) -> Unit
) {
    /**
     * Uploads one blob with bounded in-place retries for the two
     * transient protocol conflicts: 409 `conflict` (blob is being GC
     * claimed; protocol says retry shortly) and 429 with a short
     * `Retry-After` (<= 10s; longer waits go through the pause
     * machinery instead of blocking the sync mutex). 413/429-long/
     * terminal errors propagate to the caller's `noteApiError`.
     */
    suspend fun uploadBlobWithRetry(hash: String, wire: ByteArray) {
        var conflictRetries = 0
        var rateLimitRetried = false
        while (true) {
            try {
                api.uploadBlob(vaultId, hash, wire)
                return
            } catch (e: ApiException) {
                when {
                    e.code == "conflict" && conflictRetries < MAX_BLOB_UPLOAD_CONFLICT_RETRIES -> {
                        conflictRetries++
                        delay(500L shl (conflictRetries - 1))
                    }
                    (e.code == "rate_limited" || e.status == 429) && !rateLimitRetried -> {
                        val waitSeconds = e.details?.retryAfterSeconds ?: throw e
                        if (waitSeconds > 10) throw e
                        rateLimitRetried = true
                        delay(waitSeconds.coerceAtLeast(1) * 1000)
                    }
                    else -> throw e
                }
            }
        }
    }

    /**
     * Re-uploads exactly the chunks the server named in `details.missing`
     * (protocol §4.2: unreferenced blobs are GC'd after a 120s grace).
     * Re-encrypts each missing chunk from [target] (fresh nonce => new
     * cipher hash) and updates [refs] in place. Returns false when none
     * of the missing hashes belong to [refs].
     */
    suspend fun repairMissingBlobs(
        target: File,
        fileId: String,
        refs: MutableList<ChunkRef>,
        missing: Set<String>,
        pathForError: String
    ): Boolean {
        val indices = refs.indices.filter { refs[it].cipherHash in missing }.toSet()
        if (indices.isEmpty()) return false
        onEvent("missing_blobs_repair:$pathForError:chunks=${indices.size}")
        coroutineScope {
            val uploads = mutableListOf<Deferred<Unit>>()
            SyncFileIo.streamChunks(target) { index, chunk ->
                if (index in indices) {
                    if (SyncFileIo.sha256Hex(chunk) != refs[index].plainHash) {
                        throw IllegalStateException("file changed during upload: $pathForError")
                    }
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
        return true
    }

    companion object {
        const val MAX_BLOB_UPLOAD_CONFLICT_RETRIES = 3
    }
}
