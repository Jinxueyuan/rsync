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
private fun idSegment(name: String, value: String): String =
    encodePathSegment(requireValidId(name, value))

private fun hashSegment(value: String): String =
    encodePathSegment(requireSha256Hex("hash", value))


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
