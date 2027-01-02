package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.authPlatform
import com.rsync.shared.crypto.KeyEnvelopeDto
import com.rsync.shared.createHttpClient
import com.rsync.shared.nowMillis
import com.rsync.shared.protocol.*
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException
import kotlinx.serialization.encodeToString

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


/** Percent-encodes one URL path segment (`/` -> %2F, `?`/`#`/space, ...). */
internal fun encodePathSegment(value: String): String = value.encodeURLPathPart()

/** Validates [value] as an ID, then percent-encodes it as a path segment. */
internal fun idSegment(name: String, value: String): String =
    encodePathSegment(requireValidId(name, value))

internal fun hashSegment(value: String): String =
    encodePathSegment(requireSha256Hex("hash", value))


class ApiClient(
    baseUrl: String,
    val http: HttpClient = createHttpClient(),
    /** Injectable clock for token-expiry logic (tests). */
    internal val clock: () -> Long = { nowMillis() },
    /** Injectable sleep for commit-retry backoff (tests). */
    internal val commitRetrySleeper: suspend (Long) -> Unit = { delay(it) }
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

    internal fun noteAccessExpiry(expiresInSeconds: Long) {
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

    internal fun updateTokens(t: StoredTokens) {
        val hasTokens = t.accessToken != null || t.refreshToken != null || t.sessionId != null
        tokens = t.copy(origin = if (hasTokens) origin else null)
        onTokensChanged?.invoke(tokens)
    }

    /** Defense in depth before a refresh token leaves the device. */
    internal fun requireTokenOrigin() {
        if ((tokens.accessToken != null || tokens.refreshToken != null) && tokens.origin != origin) {
            clearTokens()
            throw ApiException(0, "token_origin_mismatch", "登录令牌与当前服务器不匹配，已清除")
        }
    }

    private fun url(path: String): String {
        val normalized = if (path.startsWith("/")) path else "/$path"
        return baseUrl + "/api/v1" + normalized
    }

    internal suspend fun send(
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
    internal suspend fun authorize(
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
    internal suspend fun refreshForStepUp() {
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

    internal suspend inline fun <reified T> decode(resp: HttpResponse): T {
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
    // Auth & sessions (implemented in ApiClientAuth.kt)
    // -----------------------------------------------------------------------

    suspend fun fetchServerConfig(): ServerConfigDto = fetchServerConfigImpl()

    suspend fun register(
        email: String,
        password: String,
        turnstileToken: String,
        deviceId: String,
        deviceName: String,
        platform: String = authPlatform()
    ): RegisterOutcome = registerImpl(email, password, turnstileToken, deviceId, deviceName, platform)

    suspend fun login(
        email: String,
        password: String,
        turnstileToken: String,
        deviceId: String,
        deviceName: String,
        platform: String = authPlatform()
    ): AuthResponse = loginImpl(email, password, turnstileToken, deviceId, deviceName, platform)

    suspend fun resendVerificationEmail(email: String) = resendVerificationEmailImpl(email)

    suspend fun forgotPassword(email: String, turnstileToken: String) = forgotPasswordImpl(email, turnstileToken)

    suspend fun logout() = logoutImpl()

    suspend fun listSessions(): List<SessionDto> = listSessionsImpl()

    suspend fun revokeSession(sessionId: String) = revokeSessionImpl(sessionId)

    // -----------------------------------------------------------------------
    // Vaults & key envelopes (implemented in ApiClientVaults.kt)
    // -----------------------------------------------------------------------

    suspend fun dashboard(): DashboardResponse = dashboardImpl()

    suspend fun createVault(request: CreateVaultRequest): VaultDto = createVaultImpl(request)

    suspend fun getKeyEnvelope(vaultId: String): KeyEnvelopeResponse = getKeyEnvelopeImpl(vaultId)

    suspend fun putKeyEnvelope(
        vaultId: String,
        expectedKeyVersion: Int,
        envelope: KeyEnvelopeDto
    ): KeyEnvelopeResponse = putKeyEnvelopeImpl(vaultId, expectedKeyVersion, envelope)

    suspend fun patchVault(vaultId: String, request: PatchVaultRequest): VaultDto = patchVaultImpl(vaultId, request)

    suspend fun deleteVault(vaultId: String) = deleteVaultImpl(vaultId)

    suspend fun createSyncToken(vaultId: String): SyncTokenResponse = createSyncTokenImpl(vaultId)

    // -----------------------------------------------------------------------
    // Sync, blobs, history & trash (implemented in ApiClientSync.kt)
    // -----------------------------------------------------------------------

    suspend fun missingBlobs(vaultId: String, hashes: List<String>): List<String> = missingBlobsImpl(vaultId, hashes)

    suspend fun uploadBlob(vaultId: String, hash: String, bytes: ByteArray) = uploadBlobImpl(vaultId, hash, bytes)

    suspend fun downloadBlob(vaultId: String, hash: String): ByteArray = downloadBlobImpl(vaultId, hash)

    suspend fun commit(vaultId: String, request: CommitRequest): CommitResponse = commitImpl(vaultId, request)

    suspend fun changes(vaultId: String, afterCursor: Long, limit: Int = 100): ChangesResponse =
        changesImpl(vaultId, afterCursor, limit)

    suspend fun snapshot(
        vaultId: String,
        afterFileId: String? = null,
        limit: Int = 100
    ): SnapshotResponse = snapshotImpl(vaultId, afterFileId, limit)

    suspend fun versions(
        vaultId: String,
        fileId: String,
        beforeRevision: Long? = null,
        limit: Int = 20
    ): VersionsResponse = versionsImpl(vaultId, fileId, beforeRevision, limit)

    suspend fun deleted(
        vaultId: String,
        beforeDeletedAt: Long? = null,
        beforeFileId: String? = null,
        limit: Int = 50
    ): DeletedResponse = deletedImpl(vaultId, beforeDeletedAt, beforeFileId, limit)

    suspend fun restore(vaultId: String, fileId: String, request: RestoreRequest): RestoreResponse =
        restoreImpl(vaultId, fileId, request)

    suspend fun purge(vaultId: String, request: PurgeRequest): PurgeResponse = purgeImpl(vaultId, request)

    suspend fun purgeStatus(vaultId: String): PurgeStatusResponse = purgeStatusImpl(vaultId)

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
