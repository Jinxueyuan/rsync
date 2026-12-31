package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.createHttpClient
import com.rsync.shared.protocol.*
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject

class ApiException(
    val status: Int,
    val code: String,
    override val message: String,
    val details: JsonObject? = null
) : Exception("$code ($status): $message")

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
)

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

private suspend fun HttpResponse.toError(): ApiException {
    val text = try { bodyAsText() } catch (_: Exception) { "" }
    val parsed = try {
        apiJson.decodeFromString(ErrorEnvelope.serializer(), text).error
    } catch (_: Exception) {
        ErrorBody("http_${status.value}", text.take(300))
    }
    return ApiException(status.value, parsed.code, parsed.message, parsed.details)
}

class ApiClient(
    baseUrl: String,
    val http: HttpClient = createHttpClient()
) {
    /** Validated/normalized base URL; construction rejects remote http etc. */
    val serverUrl: ValidatedServerUrl = validateServerBaseUrl(baseUrl)
    val baseUrl: String = serverUrl.normalizedUrl

    /** Origin tokens issued by this client are bound to. */
    val origin: String = serverUrl.origin
    var tokens: StoredTokens = StoredTokens(null, null, null)
        private set
    var onTokensChanged: ((StoredTokens) -> Unit)? = null
    private val refreshMutex = Mutex()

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
    }

    fun clearTokens() {
        tokens = StoredTokens(null, null, null)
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
        acceptBytes: Boolean = false
    ): HttpResponse {
        // accessToken is explicit: null means "send no Authorization header"
        // (login/register/refresh), never "fall back to the stored token".
        if (accessToken != null && accessToken == tokens.accessToken && tokens.origin != origin) {
            clearTokens()
            throw ApiException(0, "token_origin_mismatch", "登录令牌与当前服务器不匹配，已清除")
        }
        val token = accessToken
        return http.request(url(path)) {
            this.method = method
            if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
            if (contentType != null) header(HttpHeaders.ContentType, contentType.toString())
            if (rawBytes != null) {
                setBody(rawBytes)
            } else if (body != null) {
                setBody(body)
            }
            if (acceptBytes) {
                // Caller reads bytes from the response body.
            }
        }
    }

    private suspend fun authorize(
        method: HttpMethod,
        path: String,
        body: String? = null,
        contentType: ContentType? = null,
        rawBytes: ByteArray? = null
    ): HttpResponse {
        val usedToken = tokens.accessToken
        var resp = send(method, path, body, contentType, usedToken, rawBytes)
        if (resp.status == HttpStatusCode.Unauthorized) {
            val err = resp.toError()
            if (err.code == "unauthorized") {
                refreshAccessToken(usedToken)
                resp = send(method, path, body, contentType, tokens.accessToken, rawBytes)
            } else {
                throw err
            }
        }
        if (!resp.status.isSuccess()) throw resp.toError()
        return resp
    }

    private suspend inline fun <reified T> decode(resp: HttpResponse): T {
        val text = resp.bodyAsText()
        return apiJson.decodeFromString<T>(text)
    }

    private suspend fun refreshAccessToken(failedToken: String?) {
        refreshMutex.withLock {
            // Another coroutine may already have refreshed the token.
            if (tokens.accessToken != null && tokens.accessToken != failedToken) return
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
                if (err.status == 401) clearTokens()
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
        }
    }

    /** Forces a refresh-token rotation (used when WebSocket handshake returns 4401/4403). */
    suspend fun forceRefresh(): RefreshResponse {
        refreshMutex.withLock {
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
                if (err.status == 401) clearTokens()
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
            return refreshed
        }
    }

    // -----------------------------------------------------------------------
    // Auth
    // -----------------------------------------------------------------------

    suspend fun register(
        email: String,
        password: String,
        turnstileToken: String,
        deviceId: String,
        deviceName: String,
        platform: String = com.rsync.shared.platformName()
    ): AuthResponse {
        val resp = send(
            HttpMethod.Post, "/auth/register",
            apiJson.encodeToString(AuthRequest(email, password, turnstileToken, deviceId, deviceName, platform)),
            ContentType.Application.Json, accessToken = null
        )
        if (!resp.status.isSuccess()) throw resp.toError()
        val auth: AuthResponse = decode(resp)
        updateTokens(StoredTokens(auth.accessToken, auth.refreshToken, auth.sessionId))
        return auth
    }

    suspend fun login(
        email: String,
        password: String,
        turnstileToken: String,
        deviceId: String,
        deviceName: String,
        platform: String = com.rsync.shared.platformName()
    ): AuthResponse {
        val resp = send(
            HttpMethod.Post, "/auth/login",
            apiJson.encodeToString(AuthRequest(email, password, turnstileToken, deviceId, deviceName, platform)),
            ContentType.Application.Json, accessToken = null
        )
        if (!resp.status.isSuccess()) throw resp.toError()
        val auth: AuthResponse = decode(resp)
        updateTokens(StoredTokens(auth.accessToken, auth.refreshToken, auth.sessionId))
        return auth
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
    private data class LogoutBody(val refreshToken: String? = null)

    suspend fun listSessions(): List<SessionDto> {
        val resp = authorize(HttpMethod.Get, "/auth/sessions")
        return decode<SessionsResponse>(resp).sessions
    }

    suspend fun revokeSession(sessionId: String) {
        authorize(HttpMethod.Delete, "/auth/sessions/$sessionId")
    }

    // -----------------------------------------------------------------------
    // Vaults / dashboard
    // -----------------------------------------------------------------------

    suspend fun dashboard(): DashboardResponse {
        val resp = authorize(HttpMethod.Get, "/dashboard/vaults")
        return decode(resp)
    }

    suspend fun createVault(request: CreateVaultRequest): VaultDto {
        val resp = authorize(
            HttpMethod.Post, "/vaults",
            apiJson.encodeToString(request), ContentType.Application.Json
        )
        return decode(resp)
    }

    suspend fun getKeyEnvelope(vaultId: String): KeyEnvelopeResponse {
        val resp = authorize(HttpMethod.Get, "/vaults/$vaultId/key-envelope")
        return decode(resp)
    }

    suspend fun patchVault(vaultId: String, request: PatchVaultRequest): VaultDto {
        val resp = authorize(
            HttpMethod.Patch, "/vaults/$vaultId",
            apiJson.encodeToString(request), ContentType.Application.Json
        )
        return decode(resp)
    }

    suspend fun deleteVault(vaultId: String) {
        authorize(HttpMethod.Delete, "/vaults/$vaultId")
    }

    suspend fun createSyncToken(vaultId: String): SyncTokenResponse {
        val resp = authorize(
            HttpMethod.Post, "/vaults/$vaultId/sync-token", "{}", ContentType.Application.Json
        )
        val token: SyncTokenResponse = decode(resp)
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
        val resp = authorize(
            HttpMethod.Post, "/vaults/$vaultId/blobs/missing",
            apiJson.encodeToString(MissingBlobsRequest(hashes)), ContentType.Application.Json
        )
        return decode<MissingBlobsResponse>(resp).missing
    }

    suspend fun uploadBlob(vaultId: String, hash: String, bytes: ByteArray) {
        authorize(
            HttpMethod.Put, "/vaults/$vaultId/blobs/$hash",
            contentType = ContentType.Application.OctetStream, rawBytes = bytes
        )
    }

    suspend fun downloadBlob(vaultId: String, hash: String): ByteArray {
        val resp = authorize(HttpMethod.Get, "/vaults/$vaultId/blobs/$hash")
        return resp.readBytes()
    }

    suspend fun commit(vaultId: String, request: CommitRequest): CommitResponse {
        val resp = authorize(
            HttpMethod.Post, "/vaults/$vaultId/commits",
            apiJson.encodeToString(request), ContentType.Application.Json
        )
        return decode(resp)
    }

    suspend fun changes(vaultId: String, afterCursor: Long, limit: Int = 100): ChangesResponse {
        val resp = authorize(HttpMethod.Get, "/vaults/$vaultId/changes?after_cursor=$afterCursor&limit=$limit")
        return decode(resp)
    }

    suspend fun versions(vaultId: String, fileId: String, beforeRevision: Long? = null, limit: Int = 20): VersionsResponse {
        val query = buildString {
            append("/vaults/$vaultId/files/$fileId/versions?limit=$limit")
            if (beforeRevision != null) append("&before_revision=$beforeRevision")
        }
        val resp = authorize(HttpMethod.Get, query)
        return decode(resp)
    }

    suspend fun deleted(vaultId: String, beforeDeletedAt: Long? = null, limit: Int = 50): DeletedResponse {
        val query = buildString {
            append("/vaults/$vaultId/deleted?limit=$limit")
            if (beforeDeletedAt != null) append("&before_deleted_at=$beforeDeletedAt")
        }
        val resp = authorize(HttpMethod.Get, query)
        return decode(resp)
    }

    suspend fun restore(vaultId: String, fileId: String, request: RestoreRequest): RestoreResponse {
        val resp = authorize(
            HttpMethod.Post, "/vaults/$vaultId/files/$fileId/restore",
            apiJson.encodeToString(request), ContentType.Application.Json
        )
        return decode(resp)
    }

    suspend fun purge(vaultId: String, request: PurgeRequest): PurgeResponse {
        val resp = authorize(
            HttpMethod.Post, "/vaults/$vaultId/history/purge",
            apiJson.encodeToString(request), ContentType.Application.Json
        )
        return decode(resp)
    }

    suspend fun purgeStatus(vaultId: String): PurgeStatusResponse {
        val resp = authorize(HttpMethod.Get, "/vaults/$vaultId/history/purge-status")
        return decode(resp)
    }

    fun close() {
        http.close()
    }
}
