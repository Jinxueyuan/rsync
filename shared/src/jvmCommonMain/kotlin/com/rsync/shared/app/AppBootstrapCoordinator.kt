package com.rsync.shared.app

import com.rsync.shared.SecureStore
import com.rsync.shared.SecureStoreException
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.network.ServerUrlError
import com.rsync.shared.network.ServerUrlException
import com.rsync.shared.network.StoredTokens
import com.rsync.shared.network.serverOriginOrNull
import com.rsync.shared.network.validateServerBaseUrl
import com.rsync.shared.protocol.newDeviceId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates cold-start initialization, legacy key migration, persisted token
 * validation/origin-binding checks, and offline fallback on behalf of
 * [RsyncAppController].
 */
internal class AppBootstrapCoordinator(
    private val secure: SecureStore,
    private val isClosed: () -> Boolean,
    private val getApi: () -> ApiClient?,
    private val setApi: (ApiClient?) -> Unit,
    private val getState: () -> AppState,
    private val update: ((AppState) -> AppState) -> Unit,
    private val ensureDatabaseOpen: () -> Unit,
    private val stopAllBridges: () -> Unit,
    private val stopAllEngines: () -> Unit,
    private val clearInMemoryVaultKeys: () -> Unit,
    private val wireClient: (ApiClient) -> ApiClient,
    private val clearPersistedTokens: suspend () -> Unit,
    private val accountScopeFor: (email: String, origin: String) -> String?,
    private val getAccountScope: () -> String?,
    private val setAccountScope: (String?) -> Unit,
    private val getUserId: () -> String?,
    private val setUserId: (String?) -> Unit,
    private val clearStoredVaultKeys: suspend (scope: String?, knownVaultIds: Collection<String>) -> Unit,
    private val loadUnlockedVaultIds: suspend (scope: String?) -> Set<String>,
    private val migrateLegacyVaultKeys: suspend (scope: String) -> Unit,
    private val loadSafFolders: suspend (vaultIds: Collection<String>) -> Map<String, String>,
    private val resetSessionRevokedHandling: () -> Unit,
    private val notifyBackgroundSettings: (pausedOverride: Boolean?) -> Unit,
    private val initE2ee: suspend () -> Unit = { E2eeEngine.ensureInitialized() },
    private val createApiClient: (String) -> ApiClient = { ApiClient(it) }
) {
    private val initializing = AtomicBoolean(false)
    private val initializedOnce = AtomicBoolean(false)

    fun isInitializedOnce(): Boolean = initializedOnce.get()

    suspend fun initialize() {
        if (isClosed()) return
        if (initializedOnce.get() && getApi() != null && !getState().offline) {
            val s = getState()
            notifyBackgroundSettings(
                s.syncPaused || (s.phase == AppPhase.AUTH && !s.offline)
            )
            return
        }
        if (!initializing.compareAndSet(false, true)) return
        var completed = false
        try {
            withContext(Dispatchers.IO) {
                try {
                    initE2ee()
                    stopAllBridges()
                    stopAllEngines()
                    clearInMemoryVaultKeys()
                    runCatching { getApi()?.close() }
                    setApi(null)
                    if (isClosed()) return@withContext
                    ensureDatabaseOpen()
                    val storedBaseUrl = secure.get("base_url")
                    val rawBaseUrl = storedBaseUrl ?: "http://127.0.0.1:8787"
                    val deviceId = secure.get("device_id") ?: newDeviceId().also {
                        secure.put("device_id", it)
                    }
                    val requirePassphrase = secure.get("require_passphrase_on_start") == "1"
                    val language = secure.get("language")?.takeIf { it == "zh" || it == "en" } ?: "zh"
                    val backgroundSync = secure.get("background_sync_enabled") == "1"
                    val bootStart = secure.get("boot_start_enabled") == "1"
                    update {
                        it.copy(
                            backgroundSyncEnabled = backgroundSync,
                            bootStartEnabled = bootStart
                        )
                    }
                    val storedEmail = (secure.get("email") ?: "").trim()
                    val validated = try {
                        validateServerBaseUrl(rawBaseUrl)
                    } catch (e: ServerUrlException) {
                        clearPersistedTokens()
                        setAccountScope(null)
                        update {
                            it.copy(
                                phase = AppPhase.AUTH,
                                baseUrl = rawBaseUrl,
                                deviceId = deviceId,
                                email = storedEmail,
                                language = language,
                                requirePassphraseOnStart = requirePassphrase,
                                unlockedVaultIds = emptySet(),
                                offline = false,
                                error = if (e.code == ServerUrlError.HTTPS_REQUIRED)
                                    "server_url_https_required" else "server_url_invalid"
                            )
                        }
                        return@withContext
                    }
                    val baseUrl = validated.normalizedUrl
                    val access = secure.get("access_token")
                    val refresh = secure.get("refresh_token")
                    val sessionId = secure.get("session_id")
                    val client = wireClient(createApiClient(baseUrl))
                    var authError: String? = null
                    var authEmail = storedEmail
                    if (access != null && refresh != null) {
                        val storedOrigin = secure.get("token_origin")
                        val boundOrigin = when {
                            storedOrigin.isNullOrBlank() -> validated.origin.also {
                                secure.put("token_origin", it)
                            }
                            else -> serverOriginOrNull(storedOrigin)
                        }
                        if (boundOrigin != validated.origin) {
                            clearPersistedTokens()
                            accountScopeFor(storedEmail, boundOrigin ?: "")?.let { scope ->
                                clearStoredVaultKeys(scope, loadUnlockedVaultIds(scope))
                            }
                            secure.remove("email")
                            secure.remove("user_id")
                            setUserId(null)
                            setAccountScope(null)
                            authEmail = ""
                            authError = "err_server_changed"
                        } else {
                            val scope = accountScopeFor(storedEmail, validated.origin)
                            setAccountScope(scope)
                            val resolvedUid = secure.get("user_id")?.takeIf { it.isNotBlank() }
                                ?: AppErrorMapper.jwtSubject(access)?.also { secure.put("user_id", it) }
                            setUserId(resolvedUid)
                            scope?.let { migrateLegacyVaultKeys(it) }
                            client.loadTokens(StoredTokens(access, refresh, sessionId, validated.origin))
                            setApi(client)
                            try {
                                val dash = client.dashboard()
                                if (isClosed()) {
                                    client.close()
                                    return@withContext
                                }
                                val unlocked = loadUnlockedVaultIds(getAccountScope())
                                val safFolders = loadSafFolders(dash.vaults.map { it.id })
                                resetSessionRevokedHandling()
                                update {
                                    it.copy(
                                        phase = AppPhase.VAULTS,
                                        selectedTab = MainTab.SPACES,
                                        baseUrl = baseUrl,
                                        deviceId = deviceId,
                                        email = storedEmail,
                                        language = language,
                                        userId = getUserId() ?: "",
                                        vaults = dash.vaults,
                                        totalUsedBytes = dash.totalUsedBytes,
                                        quotaBytes = dash.quotaBytes,
                                        unlockedVaultIds = unlocked,
                                        safFolders = safFolders,
                                        offline = false,
                                        error = null
                                    )
                                }
                                return@withContext
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: ApiException) {
                                if (e.status == 401 || e.status == 403) {
                                    client.clearTokens()
                                    clearPersistedTokens()
                                    getAccountScope()?.let { sc ->
                                        clearStoredVaultKeys(sc, loadUnlockedVaultIds(sc))
                                    }
                                    secure.remove("email")
                                    secure.remove("user_id")
                                    setUserId(null)
                                    setAccountScope(null)
                                    authEmail = ""
                                    authError = "err_session_expired"
                                } else {
                                    enterOffline(baseUrl, deviceId, storedEmail, language)
                                    return@withContext
                                }
                            } catch (_: Exception) {
                                enterOffline(baseUrl, deviceId, storedEmail, language)
                                return@withContext
                            }
                        }
                    } else if (access != null || refresh != null || sessionId != null) {
                        clearPersistedTokens()
                        setAccountScope(null)
                    } else {
                        setAccountScope(null)
                    }
                    setApi(client)
                    update {
                        it.copy(
                            phase = AppPhase.AUTH,
                            baseUrl = baseUrl,
                            deviceId = deviceId,
                            email = authEmail,
                            language = language,
                            unlockedVaultIds = emptySet(),
                            offline = false,
                            error = authError
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    update {
                        it.copy(
                            phase = AppPhase.AUTH,
                            offline = false,
                            error = if (e is SecureStoreException) "err_secure_store" else "err_init_failed"
                        )
                    }
                }
            }
            completed = true
        } finally {
            initializing.set(false)
            if (completed && !isClosed()) {
                initializedOnce.set(true)
                val s = getState()
                notifyBackgroundSettings(
                    s.syncPaused || (s.phase == AppPhase.AUTH && !s.offline)
                )
            }
        }
    }

    internal suspend fun enterOffline(
        baseUrl: String,
        deviceId: String,
        email: String,
        language: String
    ) {
        val unlocked = loadUnlockedVaultIds(getAccountScope())
        update {
            it.copy(
                phase = AppPhase.AUTH,
                baseUrl = baseUrl,
                deviceId = deviceId,
                email = email,
                language = language,
                unlockedVaultIds = unlocked,
                offline = true,
                error = "err_offline"
            )
        }
    }
}
