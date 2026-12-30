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
    val sessionId: String?
)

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
    val baseUrl: String = baseUrl.trimEnd('/')
    var tokens: StoredTokens = StoredTokens(null, null, null)
        private set
    var onTokensChanged: ((StoredTokens) -> Unit)? = null
    private val refreshMutex = Mutex()

    fun loadTokens(tokens: StoredTokens) {
        this.tokens = tokens
    }

    fun clearTokens() {
        tokens = StoredTokens(null, null, null)
        onTokensChanged?.invoke(tokens)
    }

    private fun updateTokens(t: StoredTokens) {
        tokens = t
        onTokensChanged?.invoke(t)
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
        val token = accessToken ?: tokens.accessToken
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
        val payload = apiJson.encodeToString(LogoutBody(tokens.refreshToken))
        try {
            send(HttpMethod.Post, "/auth/logout", payload, ContentType.Application.Json)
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
        return decode(resp)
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
