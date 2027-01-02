package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.protocol.ChangeItem
import com.rsync.shared.protocol.ErrorEnvelope
import com.rsync.shared.protocol.isSha256Hex
import com.rsync.shared.protocol.isValidId
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * True when the server does not implement PUT key-envelope rotation
 * (older build): the route is missing (404) or the method is not allowed
 * on it (405). Callers degrade explicitly — e.g. a new vault stays at
 * key_version 1 and the user is told — instead of failing silently.
 * Note a 404 can also mean "vault not found" on a current server; the
 * distinction only matters for messaging, and both are non-retryable
 * without refetching state.
 */
fun ApiException.isKeyEnvelopeRotationUnsupported(): Boolean = status == 404 || status == 405

/**
 * Sanitized, typed view of the server error `details` object.
 *
 * The raw JSON is never retained: every field is validated against the
 * protocol shape (lower-case SHA-256 hex hashes, well-formed ids,
 * non-negative numbers) and anything else is dropped, so a compromised
 * or misconfigured server cannot smuggle arbitrary text into UI/logs
 * through details. Shapes per protocol §1.4:
 * - `missing_blobs`: [missingBlobs] — hashes to re-upload, then retry.
 * - `path_conflict`: [pathHash] + [conflictingFileId].
 * - `quota_exceeded`: [quotaBytes] + [usedBytes].
 * - `rate_limited`: [retryAfterSeconds] (also from `Retry-After`).
 * - `stale_revision`: [currentRevision] + [currentCursor].
 */
data class ApiErrorDetails(
    val missingBlobs: List<String> = emptyList(),
    val pathHash: String? = null,
    val conflictingFileId: String? = null,
    val quotaBytes: Long? = null,
    val usedBytes: Long? = null,
    val retryAfterSeconds: Long? = null,
    val currentRevision: Long? = null,
    val currentCursor: Long? = null
) {
    val isEmpty: Boolean
        get() = missingBlobs.isEmpty() && pathHash == null &&
            conflictingFileId == null && quotaBytes == null &&
            usedBytes == null && retryAfterSeconds == null &&
            currentRevision == null && currentCursor == null
}

class ApiException(
    val status: Int,
    val code: String,
    override val message: String,
    /** Typed/sanitized details, or null when the server sent none usable. */
    val details: ApiErrorDetails? = null,
    cause: Throwable? = null
) : Exception("$code ($status): $message", cause) {
    /** True for the terminal `410 vault_deleted` (stop syncing that vault). */
    val isVaultDeleted: Boolean get() = code == "vault_deleted"

    /** True when the session is gone for good and login state must clear. */
    val isSessionRevoked: Boolean get() = code == "session_revoked"
}


/**
 * Response size caps. A blob is one encrypted chunk: 2 MiB plaintext +
 * 41 bytes wire overhead (server MAX_CHUNK_BYTES is exactly that); the
 * cap leaves 64 KiB of headroom for future overhead while still bounding
 * memory. JSON responses (changes/dashboard/...) are far smaller than
 * 16 MiB in practice; error bodies are truncated at 64 KiB.
 */
internal const val MAX_BLOB_RESPONSE_BYTES = 2 * 1024 * 1024 + 64 * 1024
internal const val MAX_JSON_RESPONSE_BYTES = 16 * 1024 * 1024
internal const val MAX_ERROR_RESPONSE_BYTES = 64 * 1024


/**
 * Reads [channel] fully but never buffers more than [limit] bytes.
 * Oversize bodies are cancelled and rejected (or truncated when
 * [truncate] is set, for error bodies) instead of OOMing the client.
 */
internal suspend fun readChannelLimited(
    channel: ByteReadChannel,
    limit: Int,
    truncate: Boolean = false
): ByteArray {
    require(limit > 0) { "limit must be positive" }
    val chunks = mutableListOf<ByteArray>()
    var total = 0
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read < 0) break
        if (read == 0) continue
        if (total + read > limit) {
            if (!truncate) {
                channel.cancel()
                throw ApiException(0, "response_too_large", "服务器响应超过大小上限 ($limit 字节)")
            }
            val take = limit - total
            if (take > 0) chunks.add(buffer.copyOf(take))
            total = limit
            channel.cancel()
            break
        }
        chunks.add(buffer.copyOf(read))
        total += read
    }
    if (chunks.size == 1) return chunks[0]
    val out = ByteArray(total)
    var pos = 0
    for (chunk in chunks) {
        chunk.copyInto(out, pos)
        pos += chunk.size
    }
    return out
}

internal suspend fun HttpResponse.readBodyLimited(limit: Int, truncate: Boolean = false): ByteArray {
    val declared = contentLength()
    if (declared != null && declared > limit && !truncate) {
        // Still cancel the body channel so the connection is not left
        // with an unread oversize body.
        try { bodyAsChannel().cancel() } catch (_: Exception) { }
        throw ApiException(0, "response_too_large", "服务器响应超过大小上限 ($limit 字节)")
    }
    return readChannelLimited(bodyAsChannel(), limit, truncate)
}

/** Best-effort drain of a response body the caller does not need. */
internal suspend fun HttpResponse.discardBody() {
    try {
        readBodyLimited(MAX_ERROR_RESPONSE_BYTES, truncate = true)
    } catch (_: Exception) {
        // Ignored: the request already succeeded.
    }
}

/**
 * Maps a server error to a client-side (code, message) pair.
 *
 * The server's free-text `message` is never echoed into [ApiException]:
 * it is untrusted input (a compromised/misconfigured server or MITM on a
 * loopback dev setup could reflect tokens, paths or markup into UI/logs).
 * Only a sanitized machine-readable code survives, with a fixed local
 * message per known code and a generic one otherwise. The structured
 * `details` survive only as validated [ApiErrorDetails] (see
 * [parseErrorDetails]). Callers branch on [ApiException.code]/status and
 * details, never on message text.
 */
internal fun mapServerError(status: Int, rawCode: String?): Pair<String, String> {
    val code = rawCode?.takeIf { it.length in 1..64 && it.all { c -> c.isLetterOrDigit() || c == '_' || c == '-' } }
        ?: "http_$status"
    val message = when (code) {
        "bad_request" -> "请求参数不合法"
        "unauthorized" -> "登录已过期，请重新登录"
        "session_revoked" -> "会话已被撤销，请重新登录"
        "forbidden" -> "没有权限执行此操作"
        "email_not_verified" -> "邮箱尚未验证，请查收验证邮件"
        "registration_closed" -> "该服务器未开放注册"
        // Client-side remap of a Turnstile-gated auth 403 (see toAuthError);
        // the server itself answers generic `forbidden` there.
        "turnstile_failed" -> "人机验证未通过，请重新完成验证后再试"
        "account_disabled" -> "账号已被禁用"
        "step_up_required" -> "需要验证账号登录密码后重试"
        "invalid_password" -> "账号密码不正确"
        "not_found" -> "请求的资源不存在"
        "conflict" -> "与服务器状态冲突"
        "email_conflict" -> "该邮箱已注册"
        "name_conflict" -> "同名空间已存在"
        "stale_revision" -> "文件已被其他设备更新"
        "path_conflict" -> "路径已被其他文件占用"
        "missing_blobs" -> "服务器缺少引用的密文块"
        "cursor_expired" -> "同步游标已过期，需要全量重同步"
        "vault_deleted" -> "该空间已被删除"
        "quota_exceeded" -> "存储配额不足"
        "rate_limited" -> "请求过于频繁，请稍后再试"
        "internal_error", "internal" -> "服务器内部错误"
        else -> when (status) {
            400 -> "请求参数不合法"
            401 -> "登录已过期，请重新登录"
            403 -> "没有权限执行此操作"
            404 -> "请求的资源不存在"
            409 -> "与服务器状态冲突"
            410 -> "请求的资源已删除"
            413 -> "请求或存储配额超限"
            429 -> "请求过于频繁，请稍后再试"
            in 500..599 -> "服务器内部错误"
            // Redirects are never followed (followRedirects=false on both
            // platforms): a 3xx means the configured origin is not the
            // API origin itself (e.g. a proxy canonicalising the host).
            in 300..399 -> "服务器返回重定向，客户端不跟随跳转，请检查服务器地址是否为 API 源站"
            else -> "服务器返回错误"
        }
    }
    return code to "$message (HTTP $status)"
}

/**
 * Validates raw error `details` into [ApiErrorDetails], or null when
 * nothing usable survives. [retryAfterHeader] is the raw `Retry-After`
 * header value (delta-seconds form; the protocol mandates seconds and
 * strict compliance) and wins over `details.retry_after` when both are
 * present. Values are clamped so a bogus server cannot make the client
 * wait forever or allocate unbounded lists: the error body is already
 * capped at 64 KiB, and the missing list is additionally capped.
 */
internal fun parseErrorDetails(
    raw: JsonObject?,
    retryAfterHeader: String? = null
): ApiErrorDetails? {
    fun nonNegativeLong(key: String): Long? {
        val primitive = raw?.get(key) as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.longOrNull?.takeIf { it >= 0 }
    }
    val missing = (raw?.get("missing") as? JsonArray)
        ?.mapNotNull { element ->
            (element as? JsonPrimitive)?.contentOrNull?.takeIf { isSha256Hex(it) }
        }
        ?.distinct()
        ?.take(MAX_MISSING_BLOBS_DETAILS)
        ?: emptyList()
    val pathHash = (raw?.get("path_hash") as? JsonPrimitive)?.contentOrNull
        ?.takeIf { isSha256Hex(it) }
    val conflictingFileId = (raw?.get("conflicting_file_id") as? JsonPrimitive)
        ?.contentOrNull?.takeIf { isValidId(it) }
    val retryAfter = retryAfterHeader?.trim()?.toLongOrNull()
        ?.takeIf { it >= 0 }
        ?: nonNegativeLong("retry_after")
    val details = ApiErrorDetails(
        missingBlobs = missing,
        pathHash = pathHash,
        conflictingFileId = conflictingFileId,
        quotaBytes = nonNegativeLong("quota_bytes"),
        usedBytes = nonNegativeLong("used_bytes"),
        retryAfterSeconds = retryAfter?.coerceAtMost(MAX_RETRY_AFTER_SECONDS),
        currentRevision = nonNegativeLong("current_revision"),
        currentCursor = nonNegativeLong("current_cursor")
    )
    return details.takeUnless { it.isEmpty }
}

/** Cap on retained `details.missing` hashes (body cap bounds it anyway). */
internal const val MAX_MISSING_BLOBS_DETAILS = 4096

/** Upper bound accepted for a server-claimed `Retry-After` (seconds). */
internal const val MAX_RETRY_AFTER_SECONDS = 86_400L

/** Total attempts for one [ApiClient.commit] call (initial + retries). */
internal const val COMMIT_MAX_ATTEMPTS = 3

/** Per-request timeouts for small JSON REST calls (see ApiClient.send). */
internal const val REST_SOCKET_TIMEOUT_MS = 30_000L
internal const val REST_REQUEST_TIMEOUT_MS = 60_000L

/** Pause before the single transparent GET transport retry. */
internal const val TRANSPORT_RETRY_DELAY_MS = 500L

/** First commit-retry backoff; doubles per failed attempt (250ms, 500ms). */
internal const val COMMIT_RETRY_BASE_DELAY_MILLIS = 250L

/**
 * Cap on how long a commit retry waits out a `429` `Retry-After`. The
 * protocol asks clients to honor the header, but a commit call must not
 * block sync for minutes on a bogus/hostile value: past the cap we retry
 * anyway and let a repeated 429 surface after [COMMIT_MAX_ATTEMPTS].
 */
internal const val COMMIT_RETRY_AFTER_MAX_MILLIS = 5_000L

/**
 * True when a failed commit attempt may be retried with the *same*
 * idempotency key/body: transport failures (no definitive answer — the
 * commit may or may not have landed, which is exactly what the key
 * deduplicates) and transient HTTP statuses (`408`/`429`/`5xx`).
 * `4xx` business errors (stale revision, path conflict, missing blobs,
 * auth, step-up, ...) are definitive and never retried here; the caller
 * decides the next move. [CancellationException] is never retryable.
 */
internal fun isRetryableCommitError(error: Exception): Boolean = when (error) {
    is CancellationException -> false
    is ApiException ->
        error.isTransportFailure() ||
            error.status == 408 || error.status == 429 || error.status in 500..599
    is IOException -> true
    else -> false
}

/**
 * Backoff before the next commit attempt after attempt [failedAttempt]
 * (1-based) failed with [error]: short exponential backoff, raised to
 * the server's `Retry-After` on `429` (clamped to
 * [COMMIT_RETRY_AFTER_MAX_MILLIS]).
 */
internal fun commitRetryDelayMillis(failedAttempt: Int, error: Exception): Long {
    val backoff = COMMIT_RETRY_BASE_DELAY_MILLIS shl (failedAttempt - 1).coerceIn(0, 4)
    val retryAfterMillis = (error as? ApiException)
        ?.takeIf { it.status == 429 }
        ?.details?.retryAfterSeconds
        ?.let { seconds ->
            // Clamp before multiplying so a huge value cannot overflow.
            seconds.coerceIn(0, COMMIT_RETRY_AFTER_MAX_MILLIS / 1000) * 1000
        }
    return maxOf(backoff, retryAfterMillis ?: 0L)
}

private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

/**
 * Generates a commit idempotency key: a 26-char ULID (48-bit millis +
 * 80 random bits), same shape as [newUlid] but without its libsodium
 * dependency — `newUlid` draws from `E2eeEngine.randomBytes`, which
 * throws until the crypto engine is initialized, and the network layer
 * must not fail a commit (e.g. a delete-only one) on crypto init state.
 * The key needs uniqueness, not secrecy: it is scoped by `device_id`,
 * retained 10 minutes, and only ever deduplicates the owner's own
 * retries, so [Random.Default] is sufficient.
 */
internal fun newIdempotencyKey(ms: Long): String {
    val bytes = ByteArray(16)
    bytes[0] = ((ms ushr 40) and 0xff).toByte()
    bytes[1] = ((ms ushr 32) and 0xff).toByte()
    bytes[2] = ((ms ushr 24) and 0xff).toByte()
    bytes[3] = ((ms ushr 16) and 0xff).toByte()
    bytes[4] = ((ms ushr 8) and 0xff).toByte()
    bytes[5] = (ms and 0xff).toByte()
    Random.Default.nextBytes(bytes, 6, 16)
    // Encode 128 bits into 26 Crockford base32 chars (as in newUlid).
    val chars = CharArray(26)
    var bitPos = 0
    for (i in 25 downTo 0) {
        var value = 0
        for (b in 0 until 5) {
            val byteIndex = bitPos / 8
            val bitIndex = 7 - (bitPos % 8)
            val bit = if (byteIndex < bytes.size) {
                (bytes[byteIndex].toInt() ushr bitIndex) and 1
            } else {
                0
            }
            value = (value shl 1) or bit
            bitPos++
        }
        chars[i] = CROCKFORD[value]
    }
    return chars.concatToString()
}

/**
 * Normalizes one `/changes` row from an older server build.
 *
 * Current servers null the whole snapshot (`encrypted_path` /
 * `path_hash` / `encrypted_meta` / `ciphertext_bytes` / `chunks`) when
 * the version a changelog row points at was purged. Older builds erased
 * the string fields to `""` instead and left `ciphertext_bytes` /
 * `chunks = []` behind, which downstream would read as a real (empty)
 * file snapshot. Map empty strings back to null, and when both path and
 * meta are gone the byte/chunk fields are erased too — while a
 * legitimately empty file (non-empty path/meta, `chunks = []`,
 * `ciphertext_bytes = 0`) passes through untouched.
 */
internal fun ChangeItem.normalizedErasedSnapshot(): ChangeItem {
    val path = encryptedPath?.takeIf { it.isNotEmpty() }
    val hash = pathHash?.takeIf { it.isNotEmpty() }
    val meta = encryptedMeta?.takeIf { it.isNotEmpty() }
    val erased = path == null && meta == null
    if (path == encryptedPath && hash == pathHash && meta == encryptedMeta && !erased) {
        return this
    }
    return copy(
        encryptedPath = path,
        pathHash = hash,
        encryptedMeta = meta,
        ciphertextBytes = if (erased) null else ciphertextBytes,
        chunks = if (erased) null else chunks
    )
}

internal suspend fun HttpResponse.toError(): ApiException {
    val text = try {
        readBodyLimited(MAX_ERROR_RESPONSE_BYTES, truncate = true).decodeToString()
    } catch (_: Exception) { "" }
    val parsed = try {
        apiJson.decodeFromString(ErrorEnvelope.serializer(), text).error
    } catch (_: Exception) {
        null
    }
    val (code, message) = mapServerError(status.value, parsed?.code)
    val details = parseErrorDetails(
        parsed?.details,
        retryAfterHeader = headers[HttpHeaders.RetryAfter]
    )
    return ApiException(status.value, code, message, details = details)
}

/**
 * Like [toError], but with auth-endpoint semantics: a 401 means bad
 * credentials, not expiry; and on Turnstile-gated endpoints
 * (login/register/forgot-password) a generic `403 forbidden` is the
 * server's Turnstile rejection (protocol §2: verification failure is
 * `403 forbidden`, indistinguishable by code alone), so it is remapped
 * to the client-side code `turnstile_failed` for an actionable message.
 * Other 403s (e.g. `email_not_verified`, `account_disabled`, or a
 * forbidden on a non-gated endpoint like resend-verification) keep
 * their original code/message.
 */
internal suspend fun HttpResponse.toAuthError(turnstileGated: Boolean = false): ApiException {
    val err = toError()
    return when {
        err.status == 401 ->
            ApiException(err.status, err.code, "邮箱或密码不正确 (HTTP 401)")
        turnstileGated && err.status == 403 && err.code == "forbidden" ->
            ApiException(
                err.status, "turnstile_failed",
                "人机验证未通过，请重新完成验证后再试 (HTTP 403)",
                details = err.details
            )
        else -> err
    }
}

/**
 * Wraps a transport-level failure (no HTTP response at all: socket /
 * connect / request timeout, connection reset, DNS, TLS) into a typed
 * [ApiException] with status 0 and a fixed local message. Raw Ktor /
 * OkHttp exception text ("Socket timeout has expired [url=...]") must
 * never reach UI or logs: it is unlocalized and embeds the request URL.
 * Timeout flavours get `network_timeout`, everything else
 * `network_error`; callers retry/branch on the code, and the original
 * exception survives only as [ApiException.cause] for diagnosis.
 */
internal fun transportApiException(e: Exception): ApiException {
    if (e is ApiException) return e
    val name = e::class.simpleName.orEmpty()
    val timedOut = name.contains("Timeout", ignoreCase = true) ||
        e.message?.contains("timeout", ignoreCase = true) == true
    return if (timedOut) {
        ApiException(0, "network_timeout", "网络连接超时，请检查网络后重试", cause = e)
    } else {
        ApiException(0, "network_error", "网络连接失败，请检查网络与服务器地址", cause = e)
    }
}

/** True for transport failures worth an automatic retry (see above). */
internal fun ApiException.isTransportFailure(): Boolean =
    status == 0 && (code == "network_timeout" || code == "network_error")

