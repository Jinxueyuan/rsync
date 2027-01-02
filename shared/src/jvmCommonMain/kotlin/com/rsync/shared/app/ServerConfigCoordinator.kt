package com.rsync.shared.app

import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ServerUrlException
import com.rsync.shared.network.validateServerBaseUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Coordinates public `/config` fetches, TTL caching, invalidation after
 * auth failures, base-URL editing state resets, and Turnstile submit-token
 * resolution for [RsyncAppController].
 */
internal class ServerConfigCoordinator(
    private val isClosed: () -> Boolean,
    private val getState: () -> AppState,
    private val update: ((AppState) -> AppState) -> Unit,
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val configFetchMutex = Mutex()
    @Volatile
    private var configFetchedFor: String? = null
    @Volatile
    private var configFetchedAtMs: Long = 0L

    fun setBaseUrl(url: String) {
        update { state ->
            val normalized = try {
                validateServerBaseUrl(url).normalizedUrl
            } catch (_: ServerUrlException) {
                null
            }
            if (normalized != null && normalized == state.serverConfigBaseUrl) {
                state.copy(baseUrl = url)
            } else {
                state.copy(
                    baseUrl = url,
                    serverConfigStatus = ServerConfigStatus.UNKNOWN,
                    turnstileSiteKey = null,
                    emailVerificationEnabled = false,
                    registrationEnabled = true
                )
            }
        }
    }

    suspend fun refreshServerConfig() {
        if (isClosed()) return
        val validated = try {
            validateServerBaseUrl(getState().baseUrl)
        } catch (_: ServerUrlException) {
            return
        }
        val target = validated.normalizedUrl
        fun cacheFresh(): Boolean =
            getState().serverConfigStatus == ServerConfigStatus.LOADED &&
                isServerConfigFresh(
                    configFetchedFor, configFetchedAtMs, target,
                    nowMillis()
                )
        if (cacheFresh()) return
        configFetchMutex.lock()
        try {
            if (cacheFresh()) return
            val hadLoadedForTarget =
                getState().serverConfigStatus == ServerConfigStatus.LOADED &&
                    getState().serverConfigBaseUrl == target
            if (!hadLoadedForTarget) {
                update {
                    it.copy(
                        serverConfigStatus = ServerConfigStatus.LOADING,
                        serverConfigBaseUrl = target
                    )
                }
            }
            val probe = ApiClient(target)
            try {
                val config = withContext(Dispatchers.IO) { probe.fetchServerConfig() }
                configFetchedFor = target
                configFetchedAtMs = nowMillis()
                update { state ->
                    val current = try {
                        validateServerBaseUrl(state.baseUrl).normalizedUrl
                    } catch (_: ServerUrlException) {
                        null
                    }
                    if (current != target) {
                        state
                    } else {
                        if (config.turnstileSiteKey != null &&
                            !isValidTurnstileSiteKey(config.turnstileSiteKey)
                        ) {
                            state.copy(
                                serverConfigStatus = ServerConfigStatus.FAILED,
                                serverConfigBaseUrl = target,
                                turnstileSiteKey = null,
                                emailVerificationEnabled = config.emailVerificationEnabled,
                                registrationEnabled = config.registrationEnabled
                            )
                        } else {
                            state.copy(
                                serverConfigStatus = ServerConfigStatus.LOADED,
                                serverConfigBaseUrl = target,
                                turnstileSiteKey = config.turnstileSiteKey,
                                emailVerificationEnabled = config.emailVerificationEnabled,
                                registrationEnabled = config.registrationEnabled
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!hadLoadedForTarget) {
                    update { state ->
                        if (state.serverConfigBaseUrl == target) {
                            state.copy(
                                serverConfigStatus = ServerConfigStatus.FAILED,
                                turnstileSiteKey = null,
                                emailVerificationEnabled = false,
                                registrationEnabled = true
                            )
                        } else {
                            state
                        }
                    }
                }
            } finally {
                probe.close()
            }
        } finally {
            configFetchMutex.unlock()
        }
    }

    suspend fun invalidateAfterAuthFailure() {
        configFetchedAtMs = 0L
        try {
            refreshServerConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    suspend fun resolveSubmitTurnstileToken(entered: String): String {
        val current = getState()
        resolveTurnstileToken(
            entered, current.serverConfigStatus, current.turnstileSiteKey
        )?.let { return it }
        refreshServerConfig()
        val refreshed = getState()
        return resolveTurnstileToken(
            entered, refreshed.serverConfigStatus, refreshed.turnstileSiteKey
        ) ?: throw AppErrorException("err_turnstile_required")
    }
}
