package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.authPlatform
import com.rsync.shared.authPlatformFor
import com.rsync.shared.protocol.AuthRequest
import com.rsync.shared.protocol.AuthResponse
import com.rsync.shared.protocol.ForgotPasswordRequest
import com.rsync.shared.protocol.RegisterStatusResponse
import com.rsync.shared.protocol.ResendVerificationRequest
import com.rsync.shared.protocol.ServerConfigDto
import com.rsync.shared.protocol.SessionDto
import com.rsync.shared.protocol.SessionsResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

// ---------------------------------------------------------------------------
// Public server config, authentication, and session management endpoints.
// ---------------------------------------------------------------------------

/**
 * `GET /config` — unauthenticated deployer config (Turnstile site key,
 * email-verification flag). Never sends the stored Authorization
 * header: this is also called while the user is still typing a server
 * address on the auth screen. Older servers without the endpoint
 * answer 404; callers degrade to the manual-token flow.
 */
internal suspend fun ApiClient.fetchServerConfigImpl(): ServerConfigDto {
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
internal suspend fun ApiClient.registerImpl(
    email: String,
    password: String,
    turnstileToken: String,
    deviceId: String,
    deviceName: String,
    platform: String = authPlatform()
): RegisterOutcome {
    val resp = send(
        HttpMethod.Post, "/auth/register",
        apiJson.encodeToString(
            AuthRequest(email, password, turnstileToken, deviceId, deviceName, authPlatformFor(platform))
        ),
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

internal suspend fun ApiClient.loginImpl(
    email: String,
    password: String,
    turnstileToken: String,
    deviceId: String,
    deviceName: String,
    platform: String = authPlatform()
): AuthResponse {
    val resp = send(
        HttpMethod.Post, "/auth/login",
        apiJson.encodeToString(
            AuthRequest(email, password, turnstileToken, deviceId, deviceName, authPlatformFor(platform))
        ),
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
internal suspend fun ApiClient.resendVerificationEmailImpl(email: String) {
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
internal suspend fun ApiClient.forgotPasswordImpl(email: String, turnstileToken: String) {
    val resp = send(
        HttpMethod.Post, "/auth/forgot-password",
        apiJson.encodeToString(ForgotPasswordRequest(email, turnstileToken)),
        ContentType.Application.Json, accessToken = null
    )
    if (!resp.status.isSuccess()) throw resp.toAuthError(turnstileGated = true)
    resp.discardBody()
}

internal suspend fun ApiClient.logoutImpl() {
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

@Serializable
private data class LogoutBody(val refreshToken: String? = null) {
    override fun toString(): String =
        "LogoutBody(refreshToken=${if (refreshToken == null) "null" else "***"})"
}

internal suspend fun ApiClient.listSessionsImpl(): List<SessionDto> {
    val resp = authorize(HttpMethod.Get, "/auth/sessions")
    return decode<SessionsResponse>(resp).sessions
}

internal suspend fun ApiClient.revokeSessionImpl(sessionId: String) {
    authorize(HttpMethod.Delete, "/auth/sessions/${idSegment("sessionId", sessionId)}")
        .discardBody()
}
