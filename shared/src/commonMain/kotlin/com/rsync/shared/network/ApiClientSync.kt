package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.protocol.isSha256Hex
import com.rsync.shared.protocol.requireSha256Hex
import com.rsync.shared.protocol.requireValidId
import com.rsync.shared.protocol.ChangesResponse
import com.rsync.shared.protocol.CommitRequest
import com.rsync.shared.protocol.CommitResponse
import com.rsync.shared.protocol.DeletedResponse
import com.rsync.shared.protocol.MissingBlobsRequest
import com.rsync.shared.protocol.MissingBlobsResponse
import com.rsync.shared.protocol.PurgeRequest
import com.rsync.shared.protocol.PurgeResponse
import com.rsync.shared.protocol.PurgeStatusResponse
import com.rsync.shared.protocol.RestoreRequest
import com.rsync.shared.protocol.RestoreResponse
import com.rsync.shared.protocol.SnapshotResponse
import com.rsync.shared.protocol.VersionsResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString

// ---------------------------------------------------------------------------
// Sync, blob transfer, history, trash restore, and purge endpoints.
// ---------------------------------------------------------------------------

internal suspend fun ApiClient.missingBlobsImpl(vaultId: String, hashes: List<String>): List<String> {
    val segment = idSegment("vaultId", vaultId)
    hashes.forEach { requireSha256Hex("hash", it) }
    if (hashes.isEmpty()) return emptyList()
    val requested = hashes.toSet()
    val missing = mutableListOf<String>()
    // The server accepts at most 200 hashes per request.
    for (batch in hashes.chunked(200)) {
        val resp = authorize(
            HttpMethod.Post, "/vaults/$segment/blobs/missing",
            apiJson.encodeToString(MissingBlobsRequest(batch)), ContentType.Application.Json,
            idempotentPost = true
        )
        val result = decode<MissingBlobsResponse>(resp).missing
        // Only trust hashes we actually asked about, in valid format.
        for (hash in result) {
            if (!isSha256Hex(hash) || hash !in requested) {
                throw ApiException(0, "invalid_response", "服务器返回了未请求的 blob hash")
            }
        }
        missing.addAll(result)
    }
    return missing
}

internal suspend fun ApiClient.uploadBlobImpl(vaultId: String, hash: String, bytes: ByteArray) {
    val path = "/vaults/${idSegment("vaultId", vaultId)}/blobs/${hashSegment(hash)}"
    require(bytes.isNotEmpty()) { "blob must not be empty" }
    require(bytes.size <= MAX_BLOB_RESPONSE_BYTES) { "blob exceeds maximum chunk size" }
    authorize(
        HttpMethod.Put, path,
        contentType = ContentType.Application.OctetStream, rawBytes = bytes,
        blobTransfer = true
    ).discardBody()
}

internal suspend fun ApiClient.downloadBlobImpl(vaultId: String, hash: String): ByteArray {
    val path = "/vaults/${idSegment("vaultId", vaultId)}/blobs/${hashSegment(hash)}"
    val resp = authorize(HttpMethod.Get, path, blobTransfer = true)
    return try {
        resp.readBodyLimited(MAX_BLOB_RESPONSE_BYTES)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw transportApiException(e)
    }
}

/**
 * `POST /vaults/{id}/commits` with idempotency-key deduplication
 * (protocol §4.4).
 *
 * When [CommitRequest.idempotencyKey] is null/empty a fresh ULID key
 * is generated for this call; a supplied key must be 1..128 chars.
 * The request is serialized exactly once and the identical body
 * (hence identical key) is reused for every retry of this call, so
 * the server returns the original result instead of applying the
 * mutations twice or answering a spurious `409 stale_revision`.
 */
internal suspend fun ApiClient.commitImpl(vaultId: String, request: CommitRequest): CommitResponse {
    // Protocol: mutations 1..50, chunks per mutation <= 65536.
    require(request.mutations.size in 1..50) { "mutations must contain 1..50 items" }
    for (mutation in request.mutations) {
        require((mutation.chunks?.size ?: 0) <= 65_536) { "chunks per mutation must be <= 65536" }
        requireValidId("fileId", mutation.fileId)
        mutation.pathHash?.let { requireSha256Hex("pathHash", it) }
        mutation.chunks?.forEach { requireSha256Hex("chunk hash", it) }
    }
    val suppliedKey = request.idempotencyKey
    require(suppliedKey == null || suppliedKey.length <= 128) {
        "idempotencyKey must be between 1 and 128 characters"
    }
    val effective = if (suppliedKey.isNullOrEmpty()) {
        request.copy(idempotencyKey = newIdempotencyKey(clock()))
    } else {
        request
    }
    // Serialize once: every attempt of this call sends byte-identical
    // body/key, which is what makes the retries safe.
    val body = apiJson.encodeToString(effective)
    val path = "/vaults/${idSegment("vaultId", vaultId)}/commits"
    var attempt = 0
    while (true) {
        attempt++
        try {
            val resp = authorize(
                HttpMethod.Post, path, body, ContentType.Application.Json,
                idempotentPost = true
            )
            return decode(resp)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (attempt >= COMMIT_MAX_ATTEMPTS || !isRetryableCommitError(e)) throw e
            commitRetrySleeper(commitRetryDelayMillis(attempt, e))
        }
    }
}

internal suspend fun ApiClient.changesImpl(vaultId: String, afterCursor: Long, limit: Int = 100): ChangesResponse {
    require(afterCursor >= 0) { "afterCursor must be >= 0" }
    // Protocol: limit 1..200 (default 100); the server 400s outside.
    require(limit in 1..200) { "limit must be between 1 and 200" }
    val resp = authorize(
        HttpMethod.Get,
        "/vaults/${idSegment("vaultId", vaultId)}/changes?after_cursor=$afterCursor&limit=$limit"
    )
    val page: ChangesResponse = decode(resp)
    // Tolerate older servers' erased snapshots ("" / [] instead of
    // nulls) so callers only ever see the current null shape; see
    // normalizedErasedSnapshot. Legit empty files are untouched.
    return page.copy(changes = page.changes.map { it.normalizedErasedSnapshot() })
}

/**
 * `GET /vaults/{id}/snapshot` (protocol §4.6): one page of the
 * vault's currently active files for first sync / full resync after
 * `410 cursor_expired`.
 */
internal suspend fun ApiClient.snapshotImpl(
    vaultId: String,
    afterFileId: String? = null,
    limit: Int = 100
): SnapshotResponse {
    require(limit in 1..200) { "limit must be between 1 and 200" }
    val query = buildString {
        append("/vaults/${idSegment("vaultId", vaultId)}/snapshot?limit=$limit")
        if (afterFileId != null) {
            append("&after_file_id=${encodePathSegment(requireValidId("afterFileId", afterFileId))}")
        }
    }
    val resp = authorize(HttpMethod.Get, query)
    return decode(resp)
}

internal suspend fun ApiClient.versionsImpl(
    vaultId: String,
    fileId: String,
    beforeRevision: Long? = null,
    limit: Int = 20
): VersionsResponse {
    // Protocol: limit 1..100 (default 20); the server 400s outside.
    require(limit in 1..100) { "limit must be between 1 and 100" }
    require(beforeRevision == null || beforeRevision >= 0) { "beforeRevision must be >= 0" }
    val query = buildString {
        append("/vaults/${idSegment("vaultId", vaultId)}/files/${idSegment("fileId", fileId)}/versions?limit=$limit")
        if (beforeRevision != null) append("&before_revision=$beforeRevision")
    }
    val resp = authorize(HttpMethod.Get, query)
    val versions: VersionsResponse = decode(resp)
    if (versions.fileId != fileId) {
        throw ApiException(0, "file_id_mismatch", "服务器返回的版本列表与请求的文件不匹配")
    }
    return versions
}

/**
 * Recycle-bin page, ordered `deleted_at DESC, file_id DESC`
 * (protocol: limit 1..100, default 50).
 */
internal suspend fun ApiClient.deletedImpl(
    vaultId: String,
    beforeDeletedAt: Long? = null,
    beforeFileId: String? = null,
    limit: Int = 50
): DeletedResponse {
    require(limit in 1..100) { "limit out of range" }
    require(beforeDeletedAt == null || beforeDeletedAt >= 0) { "beforeDeletedAt must be >= 0" }
    require((beforeDeletedAt == null) == (beforeFileId == null)) {
        "beforeDeletedAt and beforeFileId form a composite cursor; pass both or neither"
    }
    val query = buildString {
        append("/vaults/${idSegment("vaultId", vaultId)}/deleted?limit=$limit")
        if (beforeDeletedAt != null && beforeFileId != null) {
            append("&before_deleted_at=$beforeDeletedAt")
            append("&before_file_id=${encodePathSegment(requireValidId("beforeFileId", beforeFileId))}")
        }
    }
    val resp = authorize(HttpMethod.Get, query)
    return decode(resp)
}

/**
 * Restores a version. On 409 `path_conflict` the exception details
 * carry `pathHash`/`conflictingFileId`.
 */
internal suspend fun ApiClient.restoreImpl(vaultId: String, fileId: String, request: RestoreRequest): RestoreResponse {
    requireValidId("targetVersionId", request.targetVersionId)
    request.overridePathHash?.let { requireSha256Hex("overridePathHash", it) }
    val resp = authorize(
        HttpMethod.Post,
        "/vaults/${idSegment("vaultId", vaultId)}/files/${idSegment("fileId", fileId)}/restore",
        apiJson.encodeToString(request), ContentType.Application.Json
    )
    return decode(resp)
}

/**
 * `POST /vaults/{id}/history/purge` — step-up gated: requires an active
 * step-up claim (login or `POST /auth/step-up` within 600s).
 */
internal suspend fun ApiClient.purgeImpl(vaultId: String, request: PurgeRequest): PurgeResponse {
    request.fileId?.let { requireValidId("fileId", it) }
    request.versionIds?.forEach { requireValidId("versionId", it) }
    val resp = authorize(
        HttpMethod.Post, "/vaults/${idSegment("vaultId", vaultId)}/history/purge",
        apiJson.encodeToString(request), ContentType.Application.Json
    )
    return decode(resp)
}

internal suspend fun ApiClient.purgeStatusImpl(vaultId: String): PurgeStatusResponse {
    val resp = authorize(HttpMethod.Get, "/vaults/${idSegment("vaultId", vaultId)}/history/purge-status")
    return decode(resp)
}
