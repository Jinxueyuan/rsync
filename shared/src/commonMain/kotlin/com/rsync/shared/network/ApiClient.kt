package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.authPlatform
import com.rsync.shared.authPlatformFor
import com.rsync.shared.createHttpClient
import com.rsync.shared.crypto.KeyEnvelopeDto
import com.rsync.shared.nowMillis
import com.rsync.shared.protocol.*
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException
import kotlinx.serialization.encodeToString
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

data class StoredTokens(
    val accessToken: String?,
    val refreshToken: String?,
    val sessionId: String?,
    /**
     * Origin (scheme://host[:port]) of the server that issued these tokens.
     * Tokens must never be sent to a different origin; [ApiClient.loadTokens]
     * drops tokens whose origin is missing or does not match its own.
     */
    val origin: String? = null
) {
    override fun toString(): String =
        "StoredTokens(accessToken=${if (accessToken == null) "null" else "***"}, " +
            "refreshToken=${if (refreshToken == null) "null" else "***"}, " +
            "sessionId=$sessionId, origin=$origin)"
}

/** Result of [ApiClient.register]; see its doc for the two shapes. */
sealed interface RegisterOutcome {
    data class Authenticated(val auth: AuthResponse) : RegisterOutcome
    data object VerificationRequired : RegisterOutcome
}

enum class ServerUrlError {
    EMPTY,
    INVALID_URL,
    UNSUPPORTED_SCHEME,
    HTTPS_REQUIRED,
    WSS_REQUIRED,
    ORIGIN_MISMATCH
}

class ServerUrlException(
    val code: ServerUrlError,
    message: String
) : IllegalArgumentException(message)

/**
 * A validated, normalized server/WebSocket URL.
 *
 * [normalizedUrl] has a lower-case scheme/host, no trailing slash, and no
 * explicit default port. [origin] is scheme://host[:non-default-port] and is
 * what tokens are bound to (a path prefix does not change the origin).
 */
data class ValidatedServerUrl(
    val normalizedUrl: String,
    val origin: String,
    val scheme: String,
    val host: String,
    /** Explicit non-default port, or null when the scheme default applies. */
    val port: Int?,
    val isLoopback: Boolean
) {
    val effectivePort: Int
        get() = port ?: when (scheme) {
            "https", "wss" -> 443
            else -> 80
        }
}

private fun invalidUrl(message: String): Nothing =
    throw ServerUrlException(ServerUrlError.INVALID_URL, message)

/** Hosts for which plain http/ws is acceptable (local development only). */
fun isLoopbackHost(host: String): Boolean =
    host.lowercase() in setOf("localhost", "127.0.0.1", "::1")

/**
 * Validates a user-entered server base URL.
 *
 * Remote servers must use https; http is only allowed for loopback
 * (127.0.0.1 / localhost / [::1]) so the local dev server keeps working.
 * Userinfo, query strings and fragments are rejected: credentials in a URL
 * would end up in logs and the stored base_url.
 */
fun validateServerBaseUrl(raw: String): ValidatedServerUrl {
    val parsed = parseUrl(raw, setOf("http", "https"))
    if (parsed.scheme == "http" && !parsed.isLoopback) {
        throw ServerUrlException(
            ServerUrlError.HTTPS_REQUIRED,
            "远程服务器必须使用 https://（仅本机 127.0.0.1/localhost/[::1] 可使用 http://）: ${parsed.host}"
        )
    }
    return parsed
}

/**
 * Validates a server-issued WebSocket URL. Remote endpoints must use wss
 * (ws only for loopback). When [expectedBase] is given, the endpoint must
 * also be the WebSocket counterpart of that base URL — same host and port,
 * https→wss / http→ws — so a compromised or misconfigured response cannot
 * redirect the sync token to a different host.
 */
fun validateWebSocketUrl(raw: String, expectedBase: ValidatedServerUrl? = null): ValidatedServerUrl {
    val parsed = parseUrl(raw, setOf("ws", "wss"))
    if (parsed.scheme == "ws" && !parsed.isLoopback) {
        throw ServerUrlException(
            ServerUrlError.WSS_REQUIRED,
            "远程 WebSocket 必须使用 wss://（仅本机可使用 ws://）: ${parsed.host}"
        )
    }
    if (expectedBase != null) {
        val expectedScheme = if (expectedBase.scheme == "https") "wss" else "ws"
        if (parsed.scheme != expectedScheme ||
            parsed.host != expectedBase.host ||
            parsed.effectivePort != expectedBase.effectivePort
        ) {
            throw ServerUrlException(
                ServerUrlError.ORIGIN_MISMATCH,
                "WebSocket 地址与服务器地址不匹配: ${parsed.origin} vs ${expectedBase.origin}"
            )
        }
    }
    return parsed
}

/** Normalized origin of [raw] if it is a valid server base URL, else null. */
fun serverOriginOrNull(raw: String): String? =
    try {
        validateServerBaseUrl(raw).origin
    } catch (_: ServerUrlException) {
        null
    }

private fun parseUrl(raw: String, allowedSchemes: Set<String>): ValidatedServerUrl {
    val input = raw.trim()
    if (input.isEmpty()) {
        throw ServerUrlException(ServerUrlError.EMPTY, "服务器地址不能为空")
    }
    if (input.any { it <= ' ' || it == '\u007f' || it == '\\' }) {
        invalidUrl("服务器地址包含非法字符: $raw")
    }
    val schemeEnd = input.indexOf("://")
    if (schemeEnd <= 0) invalidUrl("服务器地址必须包含协议，如 https://example.com")
    val scheme = input.substring(0, schemeEnd).lowercase()
    if (scheme.any { !(it.isLetterOrDigit() || it == '+' || it == '-' || it == '.') } ||
        !scheme.first().isLetter()
    ) {
        invalidUrl("服务器地址协议非法: $raw")
    }
    if (scheme !in allowedSchemes) {
        throw ServerUrlException(
            ServerUrlError.UNSUPPORTED_SCHEME,
            "不支持的协议 $scheme://，仅允许 ${allowedSchemes.joinToString("/")}://"
        )
    }
    val rest = input.substring(schemeEnd + 3)
    if (rest.isEmpty()) invalidUrl("服务器地址缺少主机名: $raw")
    if ('?' in rest || '#' in rest) {
        invalidUrl("服务器地址不能包含查询参数或片段: $raw")
    }
    val authority = rest.substringBefore('/')
    val rawPath = if ('/' in rest) "/" + rest.substringAfter('/') else ""
    if (authority.isEmpty()) invalidUrl("服务器地址缺少主机名: $raw")
    if ('@' in authority) invalidUrl("服务器地址不能包含用户名/密码: $raw")

    val host: String
    val portText: String?
    if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        if (close < 0) invalidUrl("IPv6 地址缺少 ]: $raw")
        host = normalizeIpv6(authority.substring(1, close)) ?: invalidUrl("IPv6 地址非法: $raw")
        val tail = authority.substring(close + 1)
        portText = when {
            tail.isEmpty() -> null
            tail.startsWith(":") -> tail.substring(1)
            else -> invalidUrl("服务器地址非法: $raw")
        }
    } else {
        if (authority.count { it == ':' } > 1) {
            invalidUrl("IPv6 地址必须使用 [] 包裹: $raw")
        }
        val rawHost = authority.substringBefore(':')
        portText = if (':' in authority) authority.substringAfter(':') else null
        host = normalizeHost(rawHost) ?: invalidUrl("主机名非法: $rawHost")
    }
    val explicitPort: Int? = portText?.let { text ->
        if (text.isEmpty() || text.any { !it.isDigit() }) invalidUrl("端口非法: $text")
        val value = text.toIntOrNull() ?: invalidUrl("端口非法: $text")
        if (value !in 1..65535) invalidUrl("端口超出范围: $text")
        value
    }
    val defaultPort = if (scheme == "https" || scheme == "wss") 443 else 80
    val port = explicitPort?.takeIf { it != defaultPort }

    val path = normalizePath(rawPath)
    val hostForUrl = if (':' in host) "[$host]" else host
    val origin = buildString {
        append(scheme).append("://").append(hostForUrl)
        if (port != null) append(':').append(port)
    }
    return ValidatedServerUrl(
        normalizedUrl = origin + path,
        origin = origin,
        scheme = scheme,
        host = host,
        port = port,
        isLoopback = isLoopbackHost(host)
    )
}

private fun normalizePath(rawPath: String): String {
    if (rawPath.isEmpty() || rawPath == "/") return ""
    if ("//" in rawPath) invalidUrl("服务器地址路径非法: $rawPath")
    val allowed = "-._~!$&'()*+,;=:@%"
    var i = 0
    while (i < rawPath.length) {
        val c = rawPath[i]
        if (c == '%') {
            if (i + 2 >= rawPath.length ||
                !rawPath[i + 1].isHexDigit() || !rawPath[i + 2].isHexDigit()
            ) {
                invalidUrl("服务器地址路径包含非法百分号编码: $rawPath")
            }
            i += 3
            continue
        }
        if (!(c.isLetterOrDigit() || c == '/' || c in allowed)) {
            invalidUrl("服务器地址路径包含非法字符: $rawPath")
        }
        i++
    }
    val segments = rawPath.trim('/').split('/')
    if (segments.any { it == "." || it == ".." }) {
        invalidUrl("服务器地址路径不能包含 . 或 .. 段: $rawPath")
    }
    return rawPath.trimEnd('/')
}

private fun Char.isHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/** Returns the canonical host (lower-case, no trailing dot) or null if invalid. */
private fun normalizeHost(rawHost: String): String? {
    if (rawHost.isEmpty() || '%' in rawHost) return null
    var host = rawHost.lowercase()
    if (host.endsWith(".")) host = host.dropLast(1)
    if (host.isEmpty() || host.length > 253 || host.startsWith(".") || host.endsWith(".")) {
        return null
    }
    val labels = host.split('.')
    // Dotted-quad IPv4.
    if (labels.size == 4 && labels.all { label -> label.isNotEmpty() && label.all { it.isDigit() } }) {
        for (label in labels) {
            if (label.length > 3) return null
            if (label.length > 1 && label.startsWith("0")) return null // octal ambiguity
            if ((label.toIntOrNull() ?: return null) > 255) return null
        }
        return host
    }
    // Reject inet_aton-style spellings (2130706433, 0x7f000001, 0177.0.0.1)
    // that some URL parsers would silently reinterpret as an IP address.
    val numericLabel = { label: String ->
        label.all { it.isDigit() } ||
            (label.startsWith("0x") && label.length > 2 && label.drop(2).all { it.isHexDigit() })
    }
    if (labels.all(numericLabel)) return null
    if (labels.any { it.startsWith("0x") }) return null
    for (label in labels) {
        if (label.isEmpty() || label.length > 63) return null
        if (label.startsWith("-") || label.endsWith("-")) return null
        if (!label.all { it.isLetterOrDigit() && it.code < 128 || it == '-' }) return null
    }
    return host
}

/** Parses an IPv6 literal into 8 groups, or null if malformed. */
private fun parseIpv6Groups(input: String): IntArray? {
    var text = input.lowercase()
    if (text.isEmpty() || '%' in text) return null
    // Embedded dotted-quad tail, e.g. ::ffff:127.0.0.1
    if ('.' in text) {
        val lastColon = text.lastIndexOf(':')
        if (lastColon < 0) return null
        val v4 = text.substring(lastColon + 1)
        val octets = v4.split('.')
        if (octets.size != 4) return null
        val values = octets.map { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
            if (part.length > 1 && part.startsWith("0")) return null
            part.toIntOrNull()?.takeIf { it <= 255 } ?: return null
        }
        val hi = (values[0] shl 8) or values[1]
        val lo = (values[2] shl 8) or values[3]
        text = text.substring(0, lastColon + 1) + hi.toString(16) + ":" + lo.toString(16)
    }
    if (":::" in text) return null
    val doubleColon = text.indexOf("::")
    val groups: List<String>
    if (doubleColon >= 0) {
        if (text.indexOf("::", doubleColon + 2) >= 0) return null
        val head = text.substring(0, doubleColon)
        val tail = text.substring(doubleColon + 2)
        val headParts = if (head.isEmpty()) emptyList() else head.split(':')
        val tailParts = if (tail.isEmpty()) emptyList() else tail.split(':')
        if (headParts.size + tailParts.size > 7) return null
        groups = headParts + List(8 - headParts.size - tailParts.size) { "0" } + tailParts
    } else {
        groups = text.split(':')
        if (groups.size != 8) return null
    }
    val out = IntArray(8)
    for ((index, group) in groups.withIndex()) {
        if (group.isEmpty() || group.length > 4 || !group.all { it.isHexDigit() }) return null
        out[index] = group.toInt(16)
    }
    return out
}

/** Canonical IPv6 text (RFC 5952 style compression), or null if malformed. */
private fun normalizeIpv6(input: String): String? {
    val groups = parseIpv6Groups(input) ?: return null
    // Longest run of zero groups (length >= 2) becomes "::".
    var bestStart = -1
    var bestLen = 0
    var i = 0
    while (i < 8) {
        if (groups[i] == 0) {
            var j = i
            while (j < 8 && groups[j] == 0) j++
            if (j - i > bestLen) {
                bestStart = i
                bestLen = j - i
            }
            i = j
        } else {
            i++
        }
    }
    if (bestLen < 2) bestStart = -1
    val sb = StringBuilder()
    i = 0
    while (i < 8) {
        if (i == bestStart) {
            if (sb.isEmpty()) sb.append("::") else sb.append(':')
            i += bestLen
            if (i >= 8 && !sb.endsWith("::")) sb.append(':')
            continue
        }
        if (sb.isNotEmpty() && !sb.endsWith(':')) sb.append(':')
        sb.append(groups[i].toString(16))
        i++
    }
    if (sb.isEmpty()) return "::"
    return sb.toString()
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

/** Percent-encodes one URL path segment (`/` -> %2F, `?`/`#`/space, ...). */
internal fun encodePathSegment(value: String): String = value.encodeURLPathPart()

/** Validates [value] as an ID, then percent-encodes it as a path segment. */
private fun idSegment(name: String, value: String): String =
    encodePathSegment(requireValidId(name, value))

private fun hashSegment(value: String): String =
    encodePathSegment(requireSha256Hex("hash", value))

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

private suspend fun HttpResponse.readBodyLimited(limit: Int, truncate: Boolean = false): ByteArray {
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
private suspend fun HttpResponse.discardBody() {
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
        "step_up_required" -> "需要重新确认登录状态后重试"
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

private suspend fun HttpResponse.toError(): ApiException {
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
private suspend fun HttpResponse.toAuthError(turnstileGated: Boolean = false): ApiException {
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

class ApiClient(
    baseUrl: String,
    val http: HttpClient = createHttpClient(),
    /** Injectable clock for token-expiry logic (tests). */
    private val clock: () -> Long = { nowMillis() },
    /** Injectable sleep for commit-retry backoff (tests). */
    private val commitRetrySleeper: suspend (Long) -> Unit = { delay(it) }
) {
    /** Validated/normalized base URL; construction rejects remote http etc. */
    val serverUrl: ValidatedServerUrl = validateServerBaseUrl(baseUrl)
    val baseUrl: String = serverUrl.normalizedUrl

    /** Origin tokens issued by this client are bound to. */
    val origin: String = serverUrl.origin
    var tokens: StoredTokens = StoredTokens(null, null, null)
        private set
    var onTokensChanged: ((StoredTokens) -> Unit)? = null

    /**
     * Invoked (after tokens are already cleared) when any authenticated
     * REST call or a refresh reports `session_revoked`. The controller
     * uses it to tear down engines and return to the login screen; the
     * WS path has its own callback, this covers the REST path, which
     * previously only surfaced a generic error banner while engines kept
     * retrying with a dead session. Not invoked for login/register
     * failures (bad credentials are `unauthorized`, and no session was
     * established by that call).
     */
    var onSessionRevoked: (() -> Unit)? = null

    /**
     * Invoked with the vault id when an authenticated REST call reports
     * the terminal `410 vault_deleted`. The controller stops that
     * vault's engine and marks it deleted; sync must not retry it.
     */
    var onVaultDeleted: ((String) -> Unit)? = null
    private val refreshMutex = Mutex()

    /**
     * When the current access token expires (epoch millis), learned from
     * `access_expires_in` at login/register/refresh. In-memory only: after
     * a restart it is unknown (null) and the 401 path takes over, which is
     * preferable to persisting a new field through every token store.
     */
    @Volatile
    private var accessExpiresAtMillis: Long? = null

    /**
     * When the current access token was issued (epoch millis, local
     * clock at login/register/refresh), for step-up age checks:
     * `history/purge` and `DELETE /vaults/{id}` require token age
     * <= 600s (protocol §1.4).
     * In-memory only; unknown (null) after a restart, in which case
     * step-up operations refresh first instead of guessing.
     */
    @Volatile
    private var accessIssuedAtMillis: Long? = null

    private fun noteAccessExpiry(expiresInSeconds: Long) {
        // Clamp untrusted server values: a bogus huge lifetime must not
        // disable proactive refresh forever, a non-positive one means
        // "already expired" and triggers refresh on the next request.
        val clamped = expiresInSeconds.coerceIn(0, MAX_ACCESS_LIFETIME_SECONDS)
        val now = clock()
        accessIssuedAtMillis = now
        accessExpiresAtMillis = now + clamped * 1000
    }

    /**
     * Age of the current access token in millis, or null when unknown
     * (restored tokens). Exposed for step-up gating and tests.
     */
    fun accessTokenAgeMillis(): Long? =
        accessIssuedAtMillis?.let { (clock() - it).coerceAtLeast(0) }

    /**
     * Loads persisted tokens only if they were issued by this client's
     * origin. Tokens bound to another origin (or with no origin recorded)
     * are dropped and the change is reported so persistence is purged too —
     * they must never be sent to this server.
     */
    fun loadTokens(tokens: StoredTokens) {
        val hasTokens = tokens.accessToken != null || tokens.refreshToken != null ||
            tokens.sessionId != null
        val boundOrigin = tokens.origin?.let { serverOriginOrNull(it) }
        if (hasTokens && boundOrigin != origin) {
            clearTokens()
            return
        }
        this.tokens = tokens.copy(origin = if (hasTokens) origin else null)
        // Expiry of restored tokens is unknown; rely on the 401 path.
        accessExpiresAtMillis = null
        accessIssuedAtMillis = null
    }

    fun clearTokens() {
        tokens = StoredTokens(null, null, null)
        accessExpiresAtMillis = null
        accessIssuedAtMillis = null
        onTokensChanged?.invoke(tokens)
    }

    private fun updateTokens(t: StoredTokens) {
        val hasTokens = t.accessToken != null || t.refreshToken != null || t.sessionId != null
        tokens = t.copy(origin = if (hasTokens) origin else null)
        onTokensChanged?.invoke(tokens)
    }

    /** Defense in depth before a refresh token leaves the device. */
    private fun requireTokenOrigin() {
        if ((tokens.accessToken != null || tokens.refreshToken != null) && tokens.origin != origin) {
            clearTokens()
            throw ApiException(0, "token_origin_mismatch", "登录令牌与当前服务器不匹配，已清除")
        }
    }

    private fun url(path: String): String {
        val normalized = if (path.startsWith("/")) path else "/$path"
        return baseUrl + "/api/v1" + normalized
    }

    private suspend fun send(
        method: HttpMethod,
        path: String,
        body: String? = null,
        contentType: ContentType? = null,
        accessToken: String? = null,
        rawBytes: ByteArray? = null,
        acceptBytes: Boolean = false,
        blobTransfer: Boolean = false
    ): HttpResponse {
        // accessToken is explicit: null means "send no Authorization header"
        // (login/register/refresh), never "fall back to the stored token".
        if (accessToken != null && accessToken == tokens.accessToken && tokens.origin != origin) {
            clearTokens()
            throw ApiException(0, "token_origin_mismatch", "登录令牌与当前服务器不匹配，已清除")
        }
        val token = accessToken
        suspend fun attempt(): HttpResponse = try {
            http.request(url(path)) {
                this.method = method
                if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                if (contentType != null) header(HttpHeaders.ContentType, contentType.toString())
                if (rawBytes != null) {
                    setBody(rawBytes)
                } else if (body != null) {
                    setBody(body)
                }
                if (!blobTransfer) {
                    // Tiered timeouts: small JSON calls fail fast instead
                    // of hanging on a half-open pooled connection (VPN /
                    // network switch) for the full engine-level 90s socket
                    // timeout, which is sized for 2 MiB blob transfers and
                    // the WS heartbeat. Blob up/download keeps the
                    // engine-level defaults.
                    timeout {
                        socketTimeoutMillis = REST_SOCKET_TIMEOUT_MS
                        requestTimeoutMillis = REST_REQUEST_TIMEOUT_MS
                    }
                }
                if (acceptBytes) {
                    // Caller reads bytes from the response body.
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw transportApiException(e)
        }
        return try {
            attempt()
        } catch (e: ApiException) {
            // One transparent retry for idempotent GETs: the classic
            // failure is a dead pooled connection after a network/VPN
            // switch, and the retry lands on a fresh connection. POSTs
            // are never replayed here (Turnstile tokens are single-use;
            // commit has its own idempotency-key retry).
            if (method != HttpMethod.Get || !e.isTransportFailure()) throw e
            delay(TRANSPORT_RETRY_DELAY_MS)
            attempt()
        }
    }

    /**
     * Terminal-error bookkeeping shared by every authenticated REST
     * call: `session_revoked` clears the login state and notifies
     * [onSessionRevoked]; `vault_deleted` notifies [onVaultDeleted]
     * with the vault id parsed from [path]. Returns [err] for throwing.
     * Callbacks fire outside any lock and must not call back into this
     * client synchronously (the controller hops to its own scope).
     */
    private fun noteTerminalError(path: String, err: ApiException): ApiException {
        when {
            err.isSessionRevoked -> {
                clearTokens()
                onSessionRevoked?.invoke()
            }
            err.isVaultDeleted -> {
                vaultIdFromPath(path)?.let { onVaultDeleted?.invoke(it) }
            }
        }
        return err
    }

    /** `/vaults/{id}/...` -> id (validated), else null. */
    private fun vaultIdFromPath(path: String): String? {
        val segments = path.trim('/').split('/')
        if (segments.size < 2 || segments[0] != "vaults") return null
        return segments[1].takeIf { isValidId(it) }
    }

    /**
     * Authenticated request with proactive + reactive token refresh.
     *
     * Proactive: if the access token is known to expire within
     * [REFRESH_SKEW_MILLIS], refresh before sending instead of eating a
     * 401 round-trip (and, for non-idempotent requests, a failure).
     *
     * Reactive (401 `unauthorized`): the current server rejects expired
     * tokens in its auth layer before the handler runs, so resending is
     * safe today — but we do not rely on that alone for mutations: only
     * idempotent methods (GET/PUT/DELETE/PATCH; PUT here is
     * content-addressed blob upload) and POSTs explicitly marked
     * [idempotentPost] are resent after refresh. The marked POSTs are
     * the read-only missing-blobs check, sync-token issuance, and
     * commit — the server deduplicates commits by `idempotency_key`
     * (protocol §4.4) and [commit] always sends one, so replaying the
     * identical body cannot double-apply. Other POSTs (create vault,
     * restore, purge) refresh the token so the caller's next attempt
     * succeeds, then surface the 401 instead of silently replaying a
     * mutation.
     *
     * Step-up (403 `step_up_required`, token age > 600s on
     * `history/purge` and `DELETE /vaults/{id}`): refresh once and
     * retry once, per protocol; a second `step_up_required` surfaces
     * unchanged for the caller to guide re-login.
     * Terminal errors (`session_revoked`, `vault_deleted`) clear/notify
     * via [noteTerminalError] on every path.
     */
    private suspend fun authorize(
        method: HttpMethod,
        path: String,
        body: String? = null,
        contentType: ContentType? = null,
        rawBytes: ByteArray? = null,
        idempotentPost: Boolean = false,
        blobTransfer: Boolean = false
    ): HttpResponse {
        refreshIfExpiringSoon()
        val usedToken = tokens.accessToken
        var resp = send(method, path, body, contentType, usedToken, rawBytes, blobTransfer = blobTransfer)
        if (resp.status == HttpStatusCode.Unauthorized) {
            val err = resp.toError()
            if (err.code == "unauthorized") {
                refreshAccessToken(usedToken)
                val retryable = idempotentPost || method in IDEMPOTENT_METHODS
                if (!retryable) {
                    throw ApiException(
                        err.status, err.code,
                        "登录状态已刷新，请重试 (HTTP ${err.status})"
                    )
                }
                resp = send(method, path, body, contentType, tokens.accessToken, rawBytes, blobTransfer = blobTransfer)
            } else {
                // session_revoked (or any other 401): login state is
                // gone; clear it and let the controller tear down.
                throw noteTerminalError(path, err)
            }
        }
        if (resp.status.value == 403) {
            // Peek at the error without consuming a success body: only
            // step_up_required is recoverable here. The server rejects
            // it in the auth layer before the handler runs (token age
            // > 600s on history/purge / DELETE vault), and the protocol prescribes
            // "refresh, then retry" — so replaying even a POST is safe
            // and required. Exactly one refresh+retry; a second
            // step_up_required surfaces to the caller for re-login
            // guidance instead of looping.
            val err = resp.toError()
            if (err.code != "step_up_required") throw noteTerminalError(path, err)
            refreshAccessToken(tokens.accessToken)
            resp = send(method, path, body, contentType, tokens.accessToken, rawBytes, blobTransfer = blobTransfer)
            if (!resp.status.isSuccess()) throw noteTerminalError(path, resp.toError())
            return resp
        }
        if (!resp.status.isSuccess()) throw noteTerminalError(path, resp.toError())
        return resp
    }

    /**
     * Refreshes ahead of expiry when the expiry is known. A failed
     * proactive refresh is not fatal: the current token may still be
     * valid (skew window / clock drift), so fall through and let the
     * reactive 401 path retry the refresh if the server disagrees.
     */
    private suspend fun refreshIfExpiringSoon() {
        val expiresAt = accessExpiresAtMillis ?: return
        if (tokens.accessToken == null || tokens.refreshToken == null) return
        if (clock() < expiresAt - REFRESH_SKEW_MILLIS) return
        try {
            refreshAccessToken(tokens.accessToken)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Reactive 401 handling in authorize() is the backstop.
        }
    }

    /**
     * Pre-refresh ahead of a step-up operation (`history/purge`,
     * `DELETE /vaults/{id}`; server requires token age <= 600s,
     * protocol §1.4). When the token age is unknown (restored session)
     * or at/past [STEP_UP_REFRESH_AGE_MILLIS] and a refresh token is
     * available, refresh *before* sending so the common case never eats
     * the 403; [authorize] still refreshes+retries once if the server
     * disagrees (clock skew), and a `step_up_required` that survives
     * that surfaces unchanged for re-login guidance.
     *
     * A non-terminal refresh failure (5xx, transport error, ...) does
     * not abort the operation: the current token may still be inside
     * the window, so fall through and let the attempt decide. Only a
     * dead session (`session_revoked` / 401 from refresh) is terminal
     * and rethrown immediately.
     */
    private suspend fun refreshForStepUp() {
        val age = accessTokenAgeMillis()
        if (tokens.refreshToken == null) return
        if (age != null && age < STEP_UP_REFRESH_AGE_MILLIS) return
        try {
            refreshAccessToken(tokens.accessToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (e.isSessionRevoked || e.status == 401) throw e
            // Transient: fall through to the operation itself.
        } catch (_: IOException) {
            // Transient transport failure: same fall-through.
        }
    }

    private suspend inline fun <reified T> decode(resp: HttpResponse): T {
        val text = try {
            resp.readBodyLimited(MAX_JSON_RESPONSE_BYTES).decodeToString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            // Body-read stall/reset after headers arrived is still a
            // transport failure, not a decode error.
            throw transportApiException(e)
        }
        return apiJson.decodeFromString<T>(text)
    }

    /**
     * Single-flight refresh shared by the 401 path, proactive expiry
     * refresh and [forceRefresh]: concurrent callers coalesce onto one
     * rotation instead of each rotating (which, with refresh-token
     * rotation + reuse detection, could revoke the session).
     *
     * [failedToken] is the access token the caller found unusable (401)
     * or expiring; if the stored token has already changed, another
     * coroutine refreshed and this call is a no-op.
     */
    private suspend fun refreshAccessToken(failedToken: String?) {
        refreshMutex.withLock {
            if (tokens.accessToken != null && tokens.accessToken != failedToken) return
            doRefreshLocked()
        }
    }

    /**
     * Forces a refresh-token rotation (used when WebSocket handshake
     * returns 4401/4403). Concurrent calls coalesce: if the refresh
     * token changed while waiting for the lock, another caller already
     * rotated and the current tokens are returned without rotating again.
     */
    suspend fun forceRefresh(): RefreshResponse {
        val seenRefreshToken = tokens.refreshToken
        refreshMutex.withLock {
            if (seenRefreshToken != null && tokens.refreshToken != seenRefreshToken) {
                return RefreshResponse(
                    sessionId = tokens.sessionId ?: "",
                    accessToken = tokens.accessToken,
                    accessExpiresIn = accessExpiresAtMillis
                        ?.let { ((it - clock()) / 1000).coerceAtLeast(0) } ?: 0,
                    refreshToken = tokens.refreshToken
                )
            }
            return doRefreshLocked()
        }
    }

    /** Performs the rotation. Caller must hold [refreshMutex]. */
    private suspend fun doRefreshLocked(): RefreshResponse {
        requireTokenOrigin()
        val refreshToken = tokens.refreshToken
            ?: throw ApiException(401, "session_revoked", "missing refresh token")
        val payload = apiJson.encodeToString(RefreshRequest(refreshToken))
        val resp = send(
            HttpMethod.Post, "/auth/refresh", payload,
            ContentType.Application.Json, accessToken = null
        )
        if (!resp.status.isSuccess()) {
            val err = resp.toError()
            if (err.status == 401) {
                // Refresh token expired/revoked/replayed: the session
                // is gone. Clear login state and notify so engines
                // stop instead of retrying with dead credentials.
                // (409 conflict — a concurrent rotation won — keeps
                // tokens: the newest token may still arrive via the
                // single-flight path.)
                clearTokens()
                onSessionRevoked?.invoke()
            }
            throw err
        }
        val refreshed: RefreshResponse = decode(resp)
        updateTokens(
            StoredTokens(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken ?: refreshToken,
                sessionId = refreshed.sessionId
            )
        )
        noteAccessExpiry(refreshed.accessExpiresIn)
        return refreshed
    }

    // -----------------------------------------------------------------------
    // Public server config / auth
    // -----------------------------------------------------------------------

    /**
     * `GET /config` — unauthenticated deployer config (Turnstile site key,
     * email-verification flag). Never sends the stored Authorization
     * header: this is also called while the user is still typing a server
     * address on the auth screen. Older servers without the endpoint
     * answer 404; callers degrade to the manual-token flow.
     */
    suspend fun fetchServerConfig(): ServerConfigDto {
        val resp = send(HttpMethod.Get, "/config", accessToken = null)
        if (!resp.status.isSuccess()) throw resp.toError()
        return decode(resp)
    }

    /**
     * Registers. With email verification enabled on the server the answer
     * is `201 {"status":"verification_required"}` and NO session: that is
     * [RegisterOutcome.VerificationRequired], and no tokens are stored.
     * Otherwise registration logs in immediately, as before.
     */
    suspend fun register(
        email: String,
        password: String,
        turnstileToken: String,
        deviceId: String,
        deviceName: String,
        platform: String = authPlatform()
    ): RegisterOutcome {
        val resp = send(
            HttpMethod.Post, "/auth/register",
            apiJson.encodeToString(AuthRequest(email, password, turnstileToken, deviceId, deviceName, authPlatformFor(platform))),
            ContentType.Application.Json, accessToken = null
        )
        if (!resp.status.isSuccess()) throw resp.toAuthError(turnstileGated = true)
        val text = resp.readBodyLimited(MAX_JSON_RESPONSE_BYTES).decodeToString()
        val status = try {
            apiJson.decodeFromString(RegisterStatusResponse.serializer(), text).status
        } catch (_: Exception) {
            ""
        }
        if (status == "verification_required") {
            return RegisterOutcome.VerificationRequired
        }
        val auth: AuthResponse = apiJson.decodeFromString(text)
        updateTokens(StoredTokens(auth.accessToken, auth.refreshToken, auth.sessionId))
        noteAccessExpiry(auth.accessExpiresIn)
        return RegisterOutcome.Authenticated(auth)
    }

    suspend fun login(
        email: String,
        password: String,
        turnstileToken: String,
        deviceId: String,
        deviceName: String,
        platform: String = authPlatform()
    ): AuthResponse {
        val resp = send(
            HttpMethod.Post, "/auth/login",
            apiJson.encodeToString(AuthRequest(email, password, turnstileToken, deviceId, deviceName, authPlatformFor(platform))),
            ContentType.Application.Json, accessToken = null
        )
        if (!resp.status.isSuccess()) throw resp.toAuthError(turnstileGated = true)
        val auth: AuthResponse = decode(resp)
        updateTokens(StoredTokens(auth.accessToken, auth.refreshToken, auth.sessionId))
        noteAccessExpiry(auth.accessExpiresIn)
        return auth
    }

    /**
     * `POST /auth/resend-verification` — unauthenticated, no Turnstile.
     * The server always answers `200 {"status":"ok"}` (subject to IP /
     * per-email rate limits) so account existence is not leaked; callers
     * must word the outcome conditionally. Never sends stored tokens.
     */
    suspend fun resendVerificationEmail(email: String) {
        val resp = send(
            HttpMethod.Post, "/auth/resend-verification",
            apiJson.encodeToString(ResendVerificationRequest(email)),
            ContentType.Application.Json, accessToken = null
        )
        if (!resp.status.isSuccess()) throw resp.toAuthError()
        resp.discardBody()
    }

    /**
     * `POST /auth/forgot-password` — unauthenticated, Turnstile-gated like
     * login. Always `200 {"status":"ok"}` on success paths; the reset link
     * changes only the login password, not the E2EE master passphrase.
     * Never sends stored tokens.
     */
    suspend fun forgotPassword(email: String, turnstileToken: String) {
        val resp = send(
            HttpMethod.Post, "/auth/forgot-password",
            apiJson.encodeToString(ForgotPasswordRequest(email, turnstileToken)),
            ContentType.Application.Json, accessToken = null
        )
        if (!resp.status.isSuccess()) throw resp.toAuthError(turnstileGated = true)
        resp.discardBody()
    }

    suspend fun logout() {
        // Never send the refresh token to a mismatched origin, even to log out.
        try {
            requireTokenOrigin()
        } catch (_: ApiException) {
            return // requireTokenOrigin already cleared the tokens.
        }
        val payload = apiJson.encodeToString(LogoutBody(tokens.refreshToken))
        try {
            send(
                HttpMethod.Post, "/auth/logout", payload,
                ContentType.Application.Json, accessToken = tokens.accessToken
            )
        } catch (_: Exception) {
            // Best effort.
        }
        clearTokens()
    }

    @kotlinx.serialization.Serializable
    private data class LogoutBody(val refreshToken: String? = null) {
        override fun toString(): String =
            "LogoutBody(refreshToken=${if (refreshToken == null) "null" else "***"})"
    }

    suspend fun listSessions(): List<SessionDto> {
        val resp = authorize(HttpMethod.Get, "/auth/sessions")
        return decode<SessionsResponse>(resp).sessions
    }

    suspend fun revokeSession(sessionId: String) {
        authorize(HttpMethod.Delete, "/auth/sessions/${idSegment("sessionId", sessionId)}")
            .discardBody()
    }

    // -----------------------------------------------------------------------
    // Vaults / dashboard
    // -----------------------------------------------------------------------

    suspend fun dashboard(): DashboardResponse {
        val resp = authorize(HttpMethod.Get, "/dashboard/vaults")
        return decode(resp)
    }

    suspend fun createVault(request: CreateVaultRequest): VaultDto {
        // Null retention/maxVersions are omitted from the JSON so the
        // deployer's defaults apply; explicit values must be in the
        // server ranges or the server answers 400.
        request.retentionDays?.let {
            require(it in 1..3650) { "retentionDays must be between 1 and 3650" }
        }
        request.maxVersions?.let {
            require(it in 1..1000) { "maxVersions must be between 1 and 1000" }
        }
        val resp = authorize(
            HttpMethod.Post, "/vaults",
            apiJson.encodeToString(request), ContentType.Application.Json
        )
        return decode(resp)
    }

    suspend fun getKeyEnvelope(vaultId: String): KeyEnvelopeResponse {
        val resp = authorize(HttpMethod.Get, "/vaults/${idSegment("vaultId", vaultId)}/key-envelope")
        val envelope: KeyEnvelopeResponse = decode(resp)
        // Never hand the caller an envelope the server claims belongs to a
        // different vault than the one requested.
        if (envelope.vaultId != vaultId) {
            throw ApiException(0, "vault_id_mismatch", "服务器返回的密钥信封与请求的空间不匹配")
        }
        return envelope
    }

    /**
     * CAS key-envelope rotation: PUT /vaults/{id}/key-envelope with
     * `expected_key_version`; [envelope] must carry
     * `keyVersion == expectedKeyVersion + 1`. 409 `conflict` means another
     * device rotated first — refetch and retry. Older servers without the
     * endpoint answer 404/405 (see [isKeyEnvelopeRotationUnsupported]).
     *
     * The response envelope is verified against what was submitted: a
     * server that silently drops the recovery fields (unknown-field
     * tolerance on an old build) must surface as an explicit error, never
     * as a recovery key the user believes works but does not.
     */
    suspend fun putKeyEnvelope(
        vaultId: String,
        expectedKeyVersion: Int,
        envelope: KeyEnvelopeDto
    ): KeyEnvelopeResponse {
        require(envelope.keyVersion == expectedKeyVersion + 1) {
            "key_envelope.key_version must be expected_key_version + 1"
        }
        val resp = authorize(
            HttpMethod.Put, "/vaults/${idSegment("vaultId", vaultId)}/key-envelope",
            apiJson.encodeToString(UpdateKeyEnvelopeRequest(expectedKeyVersion, envelope)),
            ContentType.Application.Json
        )
        val result: KeyEnvelopeResponse = decode(resp)
        if (result.vaultId != vaultId) {
            throw ApiException(0, "vault_id_mismatch", "服务器返回的密钥信封与请求的空间不匹配")
        }
        if (result.keyEnvelope.keyVersion != envelope.keyVersion) {
            throw ApiException(0, "key_version_mismatch", "服务器返回的密钥版本与提交的不匹配")
        }
        if (envelope.hasRecoveryEnvelope &&
            (result.keyEnvelope.recoveryWrappedVaultKey != envelope.recoveryWrappedVaultKey ||
                result.keyEnvelope.recoveryWrapNonce != envelope.recoveryWrapNonce)
        ) {
            throw ApiException(
                0, "recovery_envelope_dropped",
                "服务器未保存恢复密钥信封，恢复密钥未生效"
            )
        }
        return result
    }

    suspend fun patchVault(vaultId: String, request: PatchVaultRequest): VaultDto {
        val resp = authorize(
            HttpMethod.Patch, "/vaults/${idSegment("vaultId", vaultId)}",
            apiJson.encodeToString(request), ContentType.Application.Json
        )
        val vault: VaultDto = decode(resp)
        if (vault.id != vaultId) {
            throw ApiException(0, "vault_id_mismatch", "服务器返回的空间与请求的不匹配")
        }
        return vault
    }

    /**
     * `DELETE /vaults/{id}` — step-up gated like `history/purge`: the
     * server requires an access token issued <= 600s ago and answers
     * 403 `step_up_required` otherwise (protocol §3.4). Pre-refreshes
     * when the token age is unknown or near the window (see
     * [refreshForStepUp]); [authorize] refreshes+retries once on a
     * 403 step-up, and a surviving `step_up_required` is thrown as-is
     * for the caller to guide the user through re-login.
     */
    suspend fun deleteVault(vaultId: String) {
        // Validate before any refresh side effect.
        val segment = idSegment("vaultId", vaultId)
        refreshForStepUp()
        authorize(HttpMethod.Delete, "/vaults/$segment").discardBody()
    }

    suspend fun createSyncToken(vaultId: String): SyncTokenResponse {
        val resp = authorize(
            HttpMethod.Post, "/vaults/${idSegment("vaultId", vaultId)}/sync-token", "{}",
            ContentType.Application.Json, idempotentPost = true
        )
        val token: SyncTokenResponse = decode(resp)
        if (token.vaultId != vaultId) {
            throw ApiException(0, "vault_id_mismatch", "服务器返回的同步令牌与请求的空间不匹配")
        }
        // The wsUrl is server-issued but still untrusted input: refuse plain
        // ws to a remote host and any endpoint that is not this server's own
        // WebSocket counterpart before the sync token is handed to WsClient.
        try {
            validateWebSocketUrl(token.wsUrl, expectedBase = serverUrl)
        } catch (e: ServerUrlException) {
            throw ApiException(0, "insecure_ws_url", e.message ?: "WebSocket 地址不安全")
        }
        return token
    }

    // -----------------------------------------------------------------------
    // Sync
    // -----------------------------------------------------------------------

    suspend fun missingBlobs(vaultId: String, hashes: List<String>): List<String> {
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

    suspend fun uploadBlob(vaultId: String, hash: String, bytes: ByteArray) {
        val path = "/vaults/${idSegment("vaultId", vaultId)}/blobs/${hashSegment(hash)}"
        require(bytes.isNotEmpty()) { "blob must not be empty" }
        require(bytes.size <= MAX_BLOB_RESPONSE_BYTES) { "blob exceeds maximum chunk size" }
        authorize(
            HttpMethod.Put, path,
            contentType = ContentType.Application.OctetStream, rawBytes = bytes,
            blobTransfer = true
        ).discardBody()
    }

    suspend fun downloadBlob(vaultId: String, hash: String): ByteArray {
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
     * Each new `commit()` call without a supplied key gets a new key —
     * a caller retrying at a higher level must supply/reuse its own key
     * if it wants deduplication across calls.
     *
     * Weak-network retries: transport failures and `408`/`429`/`5xx`
     * are retried up to [COMMIT_MAX_ATTEMPTS] total attempts with short
     * backoff (`429` honors `Retry-After`, clamped — see
     * [commitRetryDelayMillis]). `4xx` business errors surface
     * immediately. The POST is marked idempotent for [authorize], so a
     * 401 refresh also replays the same body instead of failing the
     * call. Note older servers ignore the unknown `idempotency_key`
     * field: retries there can still hit `stale_revision`, which the
     * caller's normal pull-and-merge path already handles.
     */
    suspend fun commit(vaultId: String, request: CommitRequest): CommitResponse {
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

    suspend fun changes(vaultId: String, afterCursor: Long, limit: Int = 100): ChangesResponse {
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
     * `410 cursor_expired`. Pass the previous page's
     * [SnapshotResponse.nextAfterFileId] as [afterFileId] while
     * [SnapshotResponse.hasMore]; afterwards continue from the first
     * page's `snapshotCursor` via [changes]. Protocol: limit 1..200
     * (default 100); the server 400s outside.
     */
    suspend fun snapshot(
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

    suspend fun versions(vaultId: String, fileId: String, beforeRevision: Long? = null, limit: Int = 20): VersionsResponse {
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
     * (protocol: limit 1..100, default 50). Pagination uses the
     * composite cursor: pass the last item's `deletedAt` as
     * [beforeDeletedAt] AND its `fileId` as [beforeFileId]; using the
     * timestamp alone would skip items deleted in the same millisecond.
     * [beforeFileId] without [beforeDeletedAt] is meaningless and
     * rejected locally instead of silently paging from the top.
     */
    suspend fun deleted(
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
     * carry `pathHash`/`conflictingFileId`: the caller decrypts the
     * target path locally, picks a renamed path, re-encrypts it and
     * retries with `overrideEncryptedPath`/`overridePathHash` set as a
     * pair (protocol §5.3). 409 `stale_revision` details carry the
     * current revision/cursor for a refetch-and-retry.
     */
    suspend fun restore(vaultId: String, fileId: String, request: RestoreRequest): RestoreResponse {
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
     * `POST /vaults/{id}/history/purge` — step-up gated: the server
     * requires an access token issued <= 600s ago and answers
     * 403 `step_up_required` otherwise (protocol: refresh, then retry).
     * When the token age is unknown (restored session) or close to the
     * window, refresh *before* sending so the common case never eats
     * the 403; [authorize] still refreshes+retries once if the server
     * disagrees (clock skew). If refresh is impossible the
     * `step_up_required`/`session_revoked` error surfaces for the
     * controller to guide the user to re-login.
     */
    suspend fun purge(vaultId: String, request: PurgeRequest): PurgeResponse {
        request.fileId?.let { requireValidId("fileId", it) }
        request.versionIds?.forEach { requireValidId("versionId", it) }
        refreshForStepUp()
        val resp = authorize(
            HttpMethod.Post, "/vaults/${idSegment("vaultId", vaultId)}/history/purge",
            apiJson.encodeToString(request), ContentType.Application.Json
        )
        return decode(resp)
    }

    suspend fun purgeStatus(vaultId: String): PurgeStatusResponse {
        val resp = authorize(HttpMethod.Get, "/vaults/${idSegment("vaultId", vaultId)}/history/purge-status")
        return decode(resp)
    }

    fun close() {
        http.close()
    }

    companion object {
        /** Refresh this long before the access token actually expires. */
        const val REFRESH_SKEW_MILLIS = 60_000L

        /** Server step-up window (`history/purge`, vault delete): token age <= 600s. */
        const val STEP_UP_MAX_TOKEN_AGE_MILLIS = 600_000L

        /**
         * Refresh ahead of a step-up operation once the token is this
         * old, leaving margin for clock skew and the request itself.
         */
        const val STEP_UP_REFRESH_AGE_MILLIS = STEP_UP_MAX_TOKEN_AGE_MILLIS - 60_000L

        /** Upper bound accepted for a server-claimed access-token lifetime. */
        const val MAX_ACCESS_LIFETIME_SECONDS = 24 * 60 * 60L

        private val IDEMPOTENT_METHODS = setOf(
            HttpMethod.Get, HttpMethod.Head, HttpMethod.Put,
            HttpMethod.Delete, HttpMethod.Patch
        )
    }
}
