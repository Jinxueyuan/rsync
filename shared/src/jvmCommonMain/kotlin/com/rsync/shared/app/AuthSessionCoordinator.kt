package com.rsync.shared.app

import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.network.RegisterOutcome
import com.rsync.shared.network.serverOriginOrNull
import com.rsync.shared.SecureStore
import com.rsync.shared.platformName
import com.rsync.shared.protocol.AuthResponse

/**
 * Coordinates authentication flows (login, register, verification/password
 * recovery) and device session management (list/revoke) on behalf of
 * [RsyncAppController].
 */
internal class AuthSessionCoordinator(
    private val secure: SecureStore,
    private val getApi: () -> ApiClient?,
    private val getState: () -> AppState,
    private val update: ((AppState) -> AppState) -> Unit,
    private val ensureClient: suspend () -> ApiClient,
    private val resolveSubmitTurnstileToken: suspend (String) -> String,
    private val invalidateServerConfigAfterAuthFailure: suspend () -> Unit,
    private val flushTokenPersistence: suspend () -> Unit,
    private val accountScopeFor: (email: String, origin: String) -> String?,
    private val clearAccountKeysIfChanged: suspend (previousScope: String?, newScope: String?) -> Unit,
    private val onSessionEstablished: (userId: String, accountScope: String?) -> Unit,
    private val refreshVaults: suspend (ApiClient) -> Unit,
    private val refreshBackgroundServiceIfEnabled: () -> Unit,
    private val log: (String) -> Unit,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val silentRefreshDebounceMs: Long = 10_000L
) {
    @Volatile
    private var lastSessionsRefreshAtMs: Long = 0L

    suspend fun login(email: String, password: String, turnstileToken: String, deviceName: String) {
        val token = resolveSubmitTurnstileToken(turnstileToken)
        // Remember whose stored keys are on disk before switching, so a
        // different account signing in cannot inherit them.
        val previousScope = previousPersistedScope()
        val client = ensureClient()
        val resp = try {
            client.login(
                email = email.trim(),
                password = password,
                turnstileToken = token,
                deviceId = getState().deviceId,
                deviceName = deviceName.ifBlank { "rsync " + platformName() }
            )
        } catch (e: ApiException) {
            invalidateServerConfigAfterAuthFailure()
            throw e
        }
        completeAuthenticatedSession(client, resp, previousScope)
    }

    suspend fun register(email: String, password: String, turnstileToken: String, deviceName: String) {
        val token = resolveSubmitTurnstileToken(turnstileToken)
        val previousScope = previousPersistedScope()
        val client = ensureClient()
        val outcome = try {
            client.register(
                email = email.trim(),
                password = password,
                turnstileToken = token,
                deviceId = getState().deviceId,
                deviceName = deviceName.ifBlank { "rsync " + platformName() }
            )
        } catch (e: ApiException) {
            invalidateServerConfigAfterAuthFailure()
            throw e
        }
        if (outcome is RegisterOutcome.VerificationRequired) {
            // Account created, no session until the email link is clicked.
            // Remember address+email for the sign-in that follows verification;
            // store no tokens/user id.
            secure.put("base_url", client.baseUrl)
            secure.put("email", email.trim())
            update {
                it.copy(
                    phase = AppPhase.AUTH,
                    email = email.trim(),
                    emailVerificationEnabled = true,
                    authNotice = "auth_verification_required",
                    offline = false
                )
            }
            return
        }
        val resp = (outcome as RegisterOutcome.Authenticated).auth
        completeAuthenticatedSession(client, resp, previousScope)
    }

    suspend fun resendVerificationEmail(email: String) {
        val trimmed = email.trim()
        if (trimmed.isEmpty()) throw AppErrorException("err_email_required")
        // Same client/address handling as login: a changed server address
        // clears the old server's tokens before any request.
        val client = ensureClient()
        client.resendVerificationEmail(trimmed)
        // The endpoint always answers generic success; the notice is worded
        // conditionally and must not imply the account exists.
        update { it.copy(authNotice = "auth_resend_sent", offline = false) }
    }

    suspend fun forgotPassword(email: String, turnstileToken: String) {
        val trimmed = email.trim()
        if (trimmed.isEmpty()) throw AppErrorException("err_email_required")
        val token = resolveSubmitTurnstileToken(turnstileToken)
        val client = ensureClient()
        client.forgotPassword(trimmed, token)
        update { it.copy(authNotice = "auth_forgot_sent", offline = false) }
    }

    fun shouldSkipSilentSessionsRefresh(silent: Boolean): Boolean =
        silent && nowMillis() - lastSessionsRefreshAtMs < silentRefreshDebounceMs

    suspend fun loadSessions() {
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        val sessions = client.listSessions()
        lastSessionsRefreshAtMs = nowMillis()
        update { it.copy(sessions = sessions) }
    }

    suspend fun revokeSession(sessionId: String) {
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        client.revokeSession(sessionId)
        update { it.copy(sessions = it.sessions.filterNot { s -> s.id == sessionId }) }
        log("已吊销设备会话 $sessionId")
    }

    private suspend fun previousPersistedScope(): String? = accountScopeFor(
        secure.get("email") ?: "",
        secure.get("token_origin")?.let { serverOriginOrNull(it) } ?: ""
    )

    private suspend fun completeAuthenticatedSession(
        client: ApiClient,
        resp: AuthResponse,
        previousScope: String?
    ) {
        // Token writes are queued asynchronously; land them before the
        // (possibly new) server address/email so a crash cannot pair new
        // tokens with the old origin binding.
        flushTokenPersistence()
        secure.put("base_url", client.baseUrl)
        secure.put("email", resp.user.email)
        secure.put("user_id", resp.user.id)
        val newScope = accountScopeFor(resp.user.email, client.origin)
        clearAccountKeysIfChanged(previousScope, newScope)
        onSessionEstablished(resp.user.id, newScope)
        update {
            it.copy(
                email = resp.user.email,
                userId = resp.user.id,
                offline = false,
                authNotice = null,
                deletedVaultIds = emptySet(),
                stepUpRequired = false,
                quotaExceeded = false
            )
        }
        refreshVaults(client)
        update { it.copy(phase = AppPhase.VAULTS, selectedTab = MainTab.SPACES, offline = false) }
        // A fresh session un-stops the background service that
        // lock/logout/initialize mirrored as paused.
        refreshBackgroundServiceIfEnabled()
    }
}
