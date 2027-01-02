package com.rsync.shared.app

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.KeyEnvelopeDto
import com.rsync.shared.crypto.RecoveryKey
import com.rsync.shared.db.SyncDatabase
import com.rsync.shared.db.defaultDatabaseFilePath
import com.rsync.shared.db.openSyncDatabase
import com.rsync.shared.network.ApiClient
import com.rsync.shared.SecureStoreException
import com.rsync.shared.crypto.CryptoException
import com.rsync.shared.network.ApiException
import com.rsync.shared.network.RegisterOutcome
import com.rsync.shared.network.ServerUrlError
import com.rsync.shared.network.ServerUrlException
import com.rsync.shared.network.StoredTokens
import com.rsync.shared.platformName
import com.rsync.shared.network.serverOriginOrNull
import com.rsync.shared.network.validateServerBaseUrl
import com.rsync.shared.protocol.PatchVaultRequest
import com.rsync.shared.protocol.SessionDto
import com.rsync.shared.protocol.VaultDto
import com.rsync.shared.protocol.newDeviceId
import com.rsync.shared.platform.onBackgroundSyncSettingsChanged
import com.rsync.shared.platform.refreshBackgroundSyncService
import com.rsync.shared.sync.SyncEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared application controller used by both Desktop and Android compose UIs.
 */
class RsyncAppController(
    private val databasePath: String = defaultDatabaseFilePath()
) : RsyncController {
    private val _state = MutableStateFlow(AppState())
    override val state: StateFlow<AppState> = _state.asStateFlow()

    private val secure = com.rsync.shared.createSecureStore()
    private var api: ApiClient? = null
    private var db: SyncDatabase? = null
    private val vaultKeys = ConcurrentHashMap<String, ByteArray>()
    private val closed = AtomicBoolean(false)
    private val sessionRevokedHandling = AtomicBoolean(false)

    // Actions run on a controller-owned scope so that UI composables leaving the
    // composition (phase transitions cancel rememberCoroutineScope) cannot abort
    // long-running work such as engine startup or token persistence.
    private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val safBridges = SafBridgeCoordinator(
        secure = secure,
        actionScope = actionScope,
        update = ::update,
        errorKey = { key, arg -> errorKey(key, arg) },
        onActivityChanged = ::publishSyncingVaults,
        log = ::log
    )

    private val trashManager = VaultTrashManager(
        getApi = { api },
        getState = { _state.value },
        update = ::update,
        withVaultPathKeys = { vaultId, block -> withVaultPathKeys(vaultId, block) },
        pullEngineNow = { vaultId -> vaultEngines.pullEngineNowSuspend(vaultId) },
        syncBridgeNow = { vaultId -> safBridges.syncNow(vaultId) },
        refreshVaults = { client -> refreshVaultsInternal(client) },
        log = ::log
    )

    private val vaultKeyStore = VaultKeyStore(secure = secure)

    private val serverConfig = ServerConfigCoordinator(
        isClosed = { closed.get() },
        getState = { _state.value },
        update = ::update
    )

    private val authSessions = AuthSessionCoordinator(
        secure = secure,
        getApi = { api },
        getState = { _state.value },
        update = ::update,
        ensureClient = ::ensureClient,
        resolveSubmitTurnstileToken = ::resolveSubmitTurnstileToken,
        invalidateServerConfigAfterAuthFailure = ::invalidateServerConfigAfterAuthFailure,
        flushTokenPersistence = ::flushTokenPersistence,
        accountScopeFor = ::accountScopeFor,
        clearAccountKeysIfChanged = { previousScope, newScope ->
            if (previousScope != null && previousScope != newScope) {
                clearStoredVaultKeys(previousScope, loadUnlockedVaultIds(previousScope))
            }
        },
        onSessionEstablished = { uid, scope ->
            userId = uid
            accountScope = scope
            sessionRevokedHandling.set(false)
        },
        refreshVaults = ::refreshVaultsInternal,
        refreshBackgroundServiceIfEnabled = ::refreshBackgroundServiceIfEnabled,
        log = ::log,
        silentRefreshDebounceMs = SILENT_REFRESH_DEBOUNCE_MS
    )

    private val vaultKeyOps = VaultKeyOperationsCoordinator(
        getApi = { api },
        getState = { _state.value },
        update = ::update,
        keyEnvelopeService = ::keyEnvelopeService,
        getInMemoryVaultKey = { vaultId -> vaultKeys[vaultId] },
        storeVaultKey = ::storeVaultKey,
        loadVaultKey = ::loadVaultKey,
        noteVaultKeyInfo = ::noteVaultKeyInfo,
        clearPauseForExplicitOpen = ::clearPauseForExplicitOpen,
        openVaultInternal = { vault, key, navigateToSync ->
            openVaultInternal(vault, key, navigateToSync = navigateToSync)
        },
        isVaultEngineRunning = { vaultId -> vaultEngines.isRunning(vaultId) },
        refreshVaults = ::refreshVaultsInternal,
        errorKey = ::errorKey,
        log = ::log
    )

    private val bootstrap = AppBootstrapCoordinator(
        secure = secure,
        isClosed = { closed.get() },
        getApi = { api },
        setApi = { api = it },
        getState = { _state.value },
        update = ::update,
        ensureDatabaseOpen = { if (db == null) db = openSyncDatabase(databasePath) },
        stopAllBridges = ::stopAllBridges,
        stopAllEngines = ::stopAllEngines,
        clearInMemoryVaultKeys = {
            vaultKeys.values.forEach { it.fill(0) }
            vaultKeys.clear()
        },
        wireClient = ::wireClient,
        clearPersistedTokens = ::clearPersistedTokens,
        accountScopeFor = ::accountScopeFor,
        getAccountScope = { accountScope },
        setAccountScope = { accountScope = it },
        getUserId = { userId },
        setUserId = { userId = it },
        clearStoredVaultKeys = ::clearStoredVaultKeys,
        loadUnlockedVaultIds = ::loadUnlockedVaultIds,
        migrateLegacyVaultKeys = ::migrateLegacyVaultKeys,
        loadSafFolders = ::loadSafFolders,
        resetSessionRevokedHandling = { sessionRevokedHandling.set(false) },
        notifyBackgroundSettings = ::notifyBackgroundSettings
    )

    private val vaultEngines = VaultEngineCoordinator(
        secure = secure,
        actionScope = actionScope,
        safBridges = safBridges,
        isClosed = { closed.get() },
        isInitializedOnce = { bootstrap.isInitializedOnce() },
        initializeApp = ::initialize,
        getApi = { api },
        getOrOpenDb = { db ?: openSyncDatabase(databasePath).also { db = it } },
        getExistingDb = { db },
        getState = { _state.value },
        update = ::update,
        getInMemoryVaultKey = { vaultKeys[it] },
        setInMemoryVaultKey = { vaultId, key -> vaultKeys[vaultId] = key },
        removeAndZeroVaultKey = { vaultId -> vaultKeys.remove(vaultId)?.fill(0) },
        loadVaultKey = ::loadVaultKey,
        mirrorRootPath = ::mirrorRootPath,
        validateVaultRoot = ::validateVaultRoot,
        clearPauseForExplicitOpen = ::clearPauseForExplicitOpen,
        notifyBackgroundSettings = ::notifyBackgroundSettings,
        refreshBackgroundServiceIfEnabled = ::refreshBackgroundServiceIfEnabled,
        refreshVaultsInternal = ::refreshVaultsInternal,
        onSessionRevoked = {
            if (sessionRevokedHandling.compareAndSet(false, true)) {
                actionScope.launch {
                    try {
                        withContext(Dispatchers.IO) { logoutInternal() }
                        update { it.copy(error = errorKey("err_session_expired")) }
                    } catch (_: CancellationException) {
                    } catch (_: Exception) {
                    } finally {
                        sessionRevokedHandling.set(false)
                    }
                }
            }
        },
        onVaultDeleted = ::onVaultDeleted,
        errorKey = { key, arg -> errorKey(key, arg) },
        log = ::log
    )

    // Token persistence is serialized on a dedicated single-thread dispatcher:
    // onTokensChanged fires from arbitrary engine/WS/HTTP threads and must
    // neither block them (runBlocking) nor let a later clear be overtaken by
    // an earlier refresh write. Every token write/clear goes through this
    // queue, so ordering is exactly the order callbacks were enqueued.
    private val tokenDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rsync-token-persist").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val tokenScope = CoroutineScope(SupervisorJob() + tokenDispatcher)
    @Volatile
    private var lastTokenPersist: Job? = null

    // Settings writes (language, require-passphrase, background-sync
    // toggles) are serialized on their own single thread so rapid
    // toggles cannot land out of order (last tap must win on disk too).
    private val settingsDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rsync-settings-persist").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val settingsScope = CoroutineScope(SupervisorJob() + settingsDispatcher)

    /**
     * Hash of (origin + email) scoping locally stored vault keys, so one
     * account never reads back another account's unlocked state. Null while
     * logged out / account unknown.
     */
    @Volatile
    private var accountScope: String? = null

    /**
     * Server user id (`user.id` from the auth response), persisted in the
     * secure store alongside the tokens and cleared with them. Required to
     * verify/build key-envelope AAD at key_version >= 2. Sessions stored
     * by older builds have no saved id; initialize() then falls back to
     * the access token's JWT `sub` claim (the same id the server binds).
     */
    @Volatile
    private var userId: String? = null

    private fun keyEnvelopeService(client: ApiClient): KeyEnvelopeService =
        KeyEnvelopeService(
            api = object : KeyEnvelopeApi {
                override suspend fun createVault(name: String, envelope: KeyEnvelopeDto) =
                    client.createVault(
                        com.rsync.shared.protocol.CreateVaultRequest(
                            name = name, keyEnvelope = envelope
                        )
                    )

                override suspend fun getKeyEnvelope(vaultId: String) =
                    client.getKeyEnvelope(vaultId).keyEnvelope

                override suspend fun putKeyEnvelope(
                    vaultId: String,
                    expectedKeyVersion: Int,
                    envelope: KeyEnvelopeDto
                ) = client.putKeyEnvelope(vaultId, expectedKeyVersion, envelope).keyEnvelope
            },
            userIdProvider = { userId },
            pins = object : KeyVersionPinStore {
                override suspend fun pinnedKeyVersion(vaultId: String): Int? {
                    val scope = currentAccountScope() ?: return null
                    return secure.get("key_version_pin:$scope:$vaultId")?.toIntOrNull()
                }

                override suspend fun pinKeyVersion(vaultId: String, keyVersion: Int) {
                    val scope = currentAccountScope() ?: return
                    val current = secure.get("key_version_pin:$scope:$vaultId")?.toIntOrNull()
                    if (current == null || keyVersion > current) {
                        secure.put("key_version_pin:$scope:$vaultId", keyVersion.toString())
                    }
                }
            }
        )

    private fun noteVaultKeyInfo(vaultId: String, keyVersion: Int, hasRecovery: Boolean) {
        update {
            it.copy(
                vaultKeyInfo = it.vaultKeyInfo +
                    (vaultId to VaultKeyInfo(keyVersion, hasRecovery))
            )
        }
    }

    // Coalesced file-list refreshes per vault (see scheduleFileListRefresh).

    // Silent (tab-switch) refresh debounce timestamps.
    @Volatile
    private var lastVaultRefreshAtMs = 0L

    /** Atomic CAS update; safe from engine/WS threads racing the UI. */
    private fun update(block: (AppState) -> AppState) {
        _state.update(block)
    }

    // ---- Android SAF bridge / background-sync helpers -------------------
    // The platform halves live behind expect/actual contracts
    // (sync/SafBridge.kt, platform/BackgroundSyncHook.kt): desktop
    // createSafBridge returns null and the hooks are no-ops, so every
    // call site below is platform-agnostic.

    private fun safUriKey(vaultId: String): String = safBridges.safUriKey(vaultId)

    /** Republishes the union of engine/bridge activity into state. */
    private fun publishSyncingVaults(): Unit = vaultEngines.publishSyncingVaults()

    private fun stopBridge(vaultId: String): Unit = safBridges.stopBridge(vaultId)

    private fun stopAllBridges(): Unit = safBridges.stopAllBridges()

    private fun stopEngine(vaultId: String): Boolean = vaultEngines.stopEngine(vaultId)

    private fun stopAllEngines(): Unit = vaultEngines.stopAllEngines()

    /**
     * Mirrors the background-sync settings to the platform (Android:
     * `android_sync` prefs the boot receiver / FGS read, plus service
     * start/stop). [pausedOverride] forces the mirrored paused flag
     * without changing the user's toggles (lock/logout stop the service
     * this way). Hook failures never break the caller.
     */
    private fun notifyBackgroundSettings(pausedOverride: Boolean? = null) {
        val s = _state.value
        try {
            onBackgroundSyncSettingsChanged(
                enabled = s.backgroundSyncEnabled,
                bootStart = s.bootStartEnabled,
                paused = pausedOverride ?: s.syncPaused
            )
        } catch (e: Exception) {
            log("后台同步设置同步失败: ${e::class.simpleName}")
        }
    }

    /**
     * After login / vault open: re-mirror the settings (clears a
     * lock/logout paused mirror when the user has not paused) and ask
     * the platform to reconcile the foreground service.
     */
    private fun refreshBackgroundServiceIfEnabled() {
        if (!_state.value.backgroundSyncEnabled) return
        notifyBackgroundSettings()
        try {
            refreshBackgroundSyncService()
        } catch (e: Exception) {
            log("后台同步服务刷新失败: ${e::class.simpleName}")
        }
    }

    private suspend fun loadSafFolders(vaultIds: Collection<String>): Map<String, String> =
        safBridges.loadSafFolders(vaultIds)

    /** Private mirror root for [vaultId] (saved root or the default). */
    private suspend fun mirrorRootPath(vaultId: String): String {
        secure.get("vault_root_$vaultId")?.let { return it }
        val home = System.getProperty("user.home") ?: "."
        return File(home, "RsyncVaults/$vaultId").absolutePath
    }

    /**
     * An explicit user open (unlock / stored key / retry / folder
     * change) means "sync this now": clear a session pause first
     * (resume runs async and serializes with this open on openMutex).
     * Background ensure deliberately does NOT do this — a notification
     * pause must stick until the user resumes.
     */
    private fun clearPauseForExplicitOpen() {
        if (_state.value.syncPaused) setSyncPaused(false)
    }

    private fun enqueueTokenPersist(tokens: StoredTokens) {
        if (closed.get()) return
        lastTokenPersist = tokenScope.launch {
            try {
                persistTokens(tokens)
            } catch (_: CancellationException) {
                throw CancellationException()
            } catch (e: Exception) {
                log("保存登录令牌失败: ${e::class.simpleName}")
            }
        }
    }

    private suspend fun flushTokenPersistence() {
        lastTokenPersist?.join()
    }

    /** Clears persisted tokens through the same queue, then waits for it. */
    private suspend fun clearPersistedTokens() {
        enqueueTokenPersist(StoredTokens(null, null, null, null))
        flushTokenPersistence()
    }

    private fun wireClient(client: ApiClient): ApiClient {
        client.onTokensChanged = { t -> enqueueTokenPersist(t) }
        // REST-path terminal errors: ApiClient has already cleared the
        // tokens for session_revoked. Hop to the controller scope (the
        // callback can fire on engine/WS/HTTP threads) and tear down
        // like a logout. Skipped during initialize(), which handles a
        // dead stored session itself, and while already on AUTH.
        client.onSessionRevoked = {
            if (!closed.get() && _state.value.phase != AppPhase.LOADING &&
                _state.value.phase != AppPhase.AUTH &&
                sessionRevokedHandling.compareAndSet(false, true)
            ) {
                actionScope.launch {
                    try {
                        withContext(Dispatchers.IO) { logoutInternal() }
                        update { it.copy(error = errorKey("err_session_expired")) }
                    } catch (_: CancellationException) {
                    } catch (_: Exception) {
                    } finally {
                        sessionRevokedHandling.set(false)
                    }
                }
            }
        }
        client.onVaultDeleted = { vaultId -> onVaultDeleted(vaultId) }
        return client
    }

    /**
     * Terminal `vault_deleted` for [vaultId] (from REST via ApiClient,
     * or from the engine/WS): stop its engine, drop its stored key and
     * per-vault state, remember it in [AppState.deletedVaultIds] so it
     * cannot be reopened, and refresh the vault list. Local files are
     * untouched. Idempotent per vault.
     */
    private fun onVaultDeleted(vaultId: String) {
        if (closed.get()) return
        if (vaultId in _state.value.deletedVaultIds &&
            !vaultEngines.isRunning(vaultId)
        ) {
            return
        }
        actionScope.launch {
            try {
                withContext(Dispatchers.IO) { handleVaultDeleted(vaultId) }
            } catch (_: CancellationException) {
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun handleVaultDeleted(vaultId: String) {
        val vaultName = _state.value.vaults.firstOrNull { it.id == vaultId }?.name
            ?: _state.value.openVaults.firstOrNull { it.id == vaultId }?.name
            ?: vaultId
        stopBridge(vaultId)
        stopEngine(vaultId)
        vaultKeys.remove(vaultId)?.fill(0)
        vaultEngines.cancelFileRefresh(vaultId)
        currentAccountScope()?.let { secure.remove("vault_key:$it:$vaultId") }
        secure.remove("vault_key_" + vaultId)
        secure.remove("vault_root_${vaultId}")
        // The SAF binding dies with the vault; the SAF folder's files
        // themselves are the user's and are never deleted here.
        secure.remove(safUriKey(vaultId))
        saveUnlockedVaultIds(loadUnlockedVaultIds() - vaultId)
        update { s ->
            val open = s.openVaults.filterNot { it.id == vaultId }
            val nextActive = if (s.activeVaultId != vaultId) s.activeVaultId
                             else open.firstOrNull()?.id
            s.copy(
                deletedVaultIds = s.deletedVaultIds + vaultId,
                vaults = s.vaults.filterNot { it.id == vaultId },
                openVaults = open,
                activeVaultId = nextActive,
                selectedVault = nextActive?.let { id -> open.firstOrNull { it.id == id } }
                    ?: s.selectedVault?.takeIf { it.id != vaultId },
                files = s.files.filterNot { it.vaultId == vaultId },
                skippedChangesByVault = s.skippedChangesByVault - vaultId,
                syncStatuses = s.syncStatuses - vaultId,
                folderPaths = s.folderPaths - vaultId,
                safFolders = s.safFolders - vaultId,
                folderPath = nextActive?.let { id -> s.folderPaths[id] } ?: "",
                syncStatus = nextActive?.let { id -> s.syncStatuses[id] } ?: "",
                phase = if (open.isEmpty() && s.phase == AppPhase.SYNC) AppPhase.VAULTS else s.phase,
                selectedTab = if (open.isEmpty()) MainTab.SPACES else s.selectedTab,
                error = errorKey("err_vault_deleted", vaultName)
            )
        }
        log("空间已被删除，已停止同步: $vaultName")
        // Best-effort list refresh so totals/other vaults converge; a
        // failure here must not resurrect the deleted vault in state
        // (deletedVaultIds above already guards reopening).
        api?.let { client ->
            try {
                refreshVaultsInternal(client)
                update { s ->
                    s.copy(vaults = s.vaults.filterNot { it.id in s.deletedVaultIds })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private fun accountScopeFor(email: String, origin: String): String? =
        vaultKeyStore.accountScopeFor(email, origin)

    private fun currentAccountScope(): String? {
        accountScope?.let { return it }
        val origin = api?.origin ?: return null
        return accountScopeFor(_state.value.email, origin)?.also { accountScope = it }
    }

    /**
     * Full teardown for Activity recreation / desktop window close: stops
     * every engine (which wipes its subkeys), wipes in-memory vault keys,
     * flushes pending token persistence briefly, closes api/db and cancels
     * the controller scopes. Idempotent; a recreated UI builds a fresh
     * controller and calls initialize() on it.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stopAllBridges()
        stopAllEngines()
        vaultKeys.values.forEach { it.fill(0) }
        vaultKeys.clear()
        vaultEngines.cancelAllFileRefreshes()
        actionScope.cancel()
        // Give queued token writes a bounded chance to land before exit;
        // this is teardown, not a callback path, so a short block is fine.
        runCatching {
            runBlocking { withTimeoutOrNull(2_000) { lastTokenPersist?.join() } }
        }
        tokenScope.cancel()
        runCatching { tokenDispatcher.close() }
        settingsScope.cancel()
        runCatching { settingsDispatcher.close() }
        runCatching { api?.close() }
        api = null
        runCatching { db?.close() }
        db = null
    }

    private fun log(message: String) {
        // Audit lines are shown in the UI and kept in memory; cap length so
        // a path-heavy message cannot bloat state or leak full local paths
        // into screenshots/logs.
        val capped = if (message.length > 240) message.take(237) + "..." else message
        update { it.copy(audit = (listOf(capped) + it.audit).take(50)) }
    }

    /** Encodes a localization key (+ optional argument) for [AppState.error]. */
    private fun errorKey(key: String, arg: String? = null): String =
        if (arg == null) key else key + "\u001F" + arg

    override suspend fun initialize() = bootstrap.initialize()

    private suspend fun loadUnlockedVaultIds(scope: String? = currentAccountScope()): Set<String> =
        vaultKeyStore.loadUnlockedVaultIds(scope)

    private suspend fun saveUnlockedVaultIds(ids: Set<String>) {
        vaultKeyStore.saveUnlockedVaultIds(currentAccountScope(), ids)
        update { it.copy(unlockedVaultIds = ids) }
    }

    private suspend fun migrateLegacyVaultKeys(scope: String) =
        vaultKeyStore.migrateLegacyVaultKeys(scope)

    private suspend fun clearStoredVaultKeys(scope: String?, knownVaultIds: Collection<String>) {
        val ids = knownVaultIds + _state.value.vaults.map { it.id } +
            _state.value.openVaults.map { it.id }
        vaultKeyStore.clearStoredVaultKeys(scope, ids)
    }

    private suspend fun persistTokens(t: StoredTokens) {
        if (t.accessToken != null) secure.put("access_token", t.accessToken) else secure.remove("access_token")
        if (t.refreshToken != null) secure.put("refresh_token", t.refreshToken) else secure.remove("refresh_token")
        if (t.sessionId != null) secure.put("session_id", t.sessionId) else secure.remove("session_id")
        // Record which origin issued the tokens alongside them.
        if (t.origin != null) secure.put("token_origin", t.origin) else secure.remove("token_origin")
    }

    override fun setBaseUrl(url: String) = serverConfig.setBaseUrl(url)

    override suspend fun refreshServerConfig() = serverConfig.refreshServerConfig()

    private suspend fun invalidateServerConfigAfterAuthFailure() =
        serverConfig.invalidateAfterAuthFailure()

    private suspend fun resolveSubmitTurnstileToken(entered: String): String =
        serverConfig.resolveSubmitTurnstileToken(entered)

    /**
     * Returns a client for the address currently in state, validating it
     * first (invalid or remote-http addresses throw and surface as an error
     * instead of being used silently). Switching to a different base URL
     * clears the old server's tokens before any request is made. The new
     * address itself is only persisted after a successful login/register.
     */
    private suspend fun ensureClient(): ApiClient {
        if (closed.get()) throw AppErrorException("err_controller_closed")
        val validated = validateServerBaseUrl(_state.value.baseUrl)
        if (_state.value.baseUrl != validated.normalizedUrl) {
            update { it.copy(baseUrl = validated.normalizedUrl) }
        }
        val current = api
        if (current != null && current.baseUrl == validated.normalizedUrl) return current
        val storedBaseUrl = secure.get("base_url")
        val storedNormalized = storedBaseUrl?.let {
            try {
                validateServerBaseUrl(it).normalizedUrl
            } catch (_: ServerUrlException) {
                null
            }
        }
        val persistedOrigin = secure.get("token_origin")?.let { serverOriginOrNull(it) }
        val hasPersistedTokens = secure.get("access_token") != null ||
            secure.get("refresh_token") != null
        if (current != null ||
            (storedBaseUrl != null && storedNormalized != validated.normalizedUrl) ||
            (hasPersistedTokens && persistedOrigin != validated.origin)
        ) {
            current?.clearTokens()
            clearPersistedTokens()
            // The stored user id belongs to the old server's account.
            secure.remove("user_id")
            userId = null
        }
        current?.close()
        val client = wireClient(ApiClient(validated.normalizedUrl))
        api = client
        return client
    }

    override suspend fun login(email: String, password: String, turnstileToken: String, deviceName: String) {
        runBusy { authSessions.login(email, password, turnstileToken, deviceName) }
    }

    override suspend fun register(email: String, password: String, turnstileToken: String, deviceName: String) {
        runBusy { authSessions.register(email, password, turnstileToken, deviceName) }
    }

    override suspend fun resendVerificationEmail(email: String) {
        runBusy { authSessions.resendVerificationEmail(email) }
    }

    override suspend fun forgotPassword(email: String, turnstileToken: String) {
        runBusy { authSessions.forgotPassword(email, turnstileToken) }
    }

    override suspend fun stepUp(password: String): Boolean {
        if (password.isEmpty()) {
            update { it.copy(error = errorKey("err_step_up_password_required")) }
            return false
        }
        var succeeded = false
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            client.stepUp(password)
            succeeded = true
            update { it.copy(stepUpRequired = false, error = null) }
            log("已完成敏感操作密码验证（step-up）")
        }
        return succeeded
    }

    override fun dismissStepUp() {
        update { it.copy(stepUpRequired = false) }
    }

    override suspend fun refreshVaults(silent: Boolean) {
        val client = api ?: run {
            if (!silent) update { it.copy(error = errorKey("err_not_logged_in")) }
            return
        }
        // Tab switches refresh silently and debounced: no busy lock, no
        // error banner, and no request storm when flipping tabs.
        if (silent && System.currentTimeMillis() - lastVaultRefreshAtMs < SILENT_REFRESH_DEBOUNCE_MS) return
        runBusy(silent = silent) {
            refreshVaultsInternal(client)
            lastVaultRefreshAtMs = System.currentTimeMillis()
        }
    }

    private suspend fun refreshVaultsInternal(client: ApiClient) {
        val dash = client.dashboard()
        val unlocked = loadUnlockedVaultIds()
        // SAF bindings are per-vault persisted settings; reload them
        // with the list so login/refresh always shows the stored truth.
        val safFolders = loadSafFolders(dash.vaults.map { it.id })
        update {
            it.copy(
                // A vault reported deleted this session stays hidden
                // even if a racing dashboard still lists it.
                vaults = dash.vaults.filterNot { v -> v.id in it.deletedVaultIds },
                totalUsedBytes = dash.totalUsedBytes,
                quotaBytes = dash.quotaBytes,
                unlockedVaultIds = unlocked,
                safFolders = safFolders,
                offline = false,
                quotaExceeded = it.quotaExceeded &&
                    dash.quotaBytes > 0 && dash.totalUsedBytes >= dash.quotaBytes
            )
        }
    }

    override suspend fun createVault(name: String, passphrase: String): CreatedVaultInfo? {
        var result: CreatedVaultInfo? = null
        runBusy { result = vaultKeyOps.createVault(name, passphrase) }
        return result
    }

    override fun acknowledgeRecoveryKey(vaultId: String) {
        vaultKeyOps.acknowledgeRecoveryKey(vaultId)
    }

    override suspend fun unlockAndOpen(vault: VaultDto, passphrase: String) {
        runBusy { vaultKeyOps.unlockAndOpen(vault, passphrase) }
    }

    override suspend fun recoverWithRecoveryKey(
        vaultId: String,
        recoveryKey: String,
        newPassphrase: String
    ) {
        runBusy { vaultKeyOps.recoverWithRecoveryKey(vaultId, recoveryKey, newPassphrase) }
    }

    override suspend fun enrollRecoveryKey(vaultId: String, passphrase: String?) {
        runBusy { vaultKeyOps.enrollRecoveryKey(vaultId, passphrase) }
    }

    override suspend fun changePassphrase(
        vaultId: String,
        oldPassphrase: String,
        newPassphrase: String,
        recoveryKey: String?
    ) {
        runBusy {
            vaultKeyOps.changePassphrase(vaultId, oldPassphrase, newPassphrase, recoveryKey)
        }
    }

    override suspend fun openWithStoredKey(vault: VaultDto) {
        runBusy { vaultKeyOps.openWithStoredKey(vault) }
    }

    private suspend fun storeVaultKey(vaultId: String, key: ByteArray) {
        if (_state.value.requirePassphraseOnStart) return
        val updated = vaultKeyStore.storeVaultKey(currentAccountScope(), vaultId, key)
        update { it.copy(unlockedVaultIds = updated) }
    }

    private suspend fun loadVaultKey(vaultId: String): ByteArray? =
        vaultKeyStore.loadVaultKey(currentAccountScope(), vaultId)

    /**
     * Opens [vault] on [rootOverride] (changeFolder) or its saved/default
     * root — on Android with a bound SAF folder that root is the private
     * mirror the engine syncs, and a bridge reconciles it with the SAF
     * tree. [navigateToSync] is false for in-place restarts (folder
     * change, rename) so the user stays on the tab they acted from;
     * [preserveNavigation] additionally keeps phase/selection/active
     * vault untouched (background ensure, resume-after-pause, SAF
     * rebind). A failed open throws before any navigation state changes.
     * Serialized on [openMutex]; the background-service refresh runs
     * after the lock is released so a hook can never re-enter an open.
     */
    private suspend fun openVaultInternal(
        vault: VaultDto,
        vaultKey: ByteArray,
        rootOverride: String? = null,
        navigateToSync: Boolean = true,
        preserveNavigation: Boolean = false
    ) = vaultEngines.openVaultInternal(vault, vaultKey, rootOverride, navigateToSync, preserveNavigation)

    private suspend fun validateVaultRoot(vaultId: String, rawPath: String): File =
        VaultRootValidator.validateVaultRoot(
            vaultId = vaultId,
            rawPath = rawPath,
            vaults = _state.value.vaults,
            folderPaths = _state.value.folderPaths,
            secure = secure
        )

    override suspend fun changeFolder(vaultId: String, newPath: String) {
        runBusy { vaultEngines.changeFolder(vaultId, newPath) }
    }

    override fun stopVault(vaultId: String) = vaultEngines.stopVault(vaultId)

    override fun setActiveVault(vaultId: String) {
        val vault = _state.value.openVaults.firstOrNull { it.id == vaultId }
        if (vault == null) {
            update { it.copy(error = errorKey("err_vault_not_open")) }
            return
        }
        update { s ->
            s.copy(
                activeVaultId = vaultId,
                selectedVault = vault,
                selectedTab = MainTab.SYNC,
                folderPath = s.folderPaths[vaultId] ?: s.folderPath,
                syncStatus = s.syncStatuses[vaultId] ?: ""
            )
        }
    }

    override fun selectTab(tab: MainTab) {
        update { it.copy(selectedTab = tab) }
    }

    override fun backToVaults() {
        // Engines keep running in the background; the vault list shows which ones
        // are syncing so the user can return to any of them.
        update { it.copy(phase = AppPhase.VAULTS, selectedTab = MainTab.SPACES, selectedVault = null) }
    }

    override fun clearError() {
        update { it.copy(error = null) }
    }

    override suspend fun purgeHistory(vault: VaultDto, mode: String, days: Int?, keepCount: Int?, dryRun: Boolean) {
        runBusy { trashManager.purgeHistory(vault, mode, days, keepCount, dryRun) }
    }

    /**
     * Runs [block] with the vault's path subkeys. The in-memory key of an
     * open vault is borrowed (never zeroed here — the engine owns it); a
     * key loaded from the secure store is a fresh copy and is zeroed.
     * Subkeys are always wiped. Throws `err_need_passphrase` when the
     * vault is locked, since trash paths cannot be decrypted without it.
     */
    private suspend fun <T> withVaultPathKeys(
        vaultId: String,
        block: (pathKey: ByteArray, pathMacKey: ByteArray) -> T
    ): T {
        val borrowed = vaultKeys[vaultId]
        val key = borrowed ?: loadVaultKey(vaultId)
            ?: throw AppErrorException("err_need_passphrase")
        try {
            E2eeEngine.ensureInitialized()
            val subkeys = E2eeEngine.deriveSubkeys(key)
            try {
                return block(subkeys.pathKey, subkeys.pathMacKey)
            } finally {
                subkeys.wipe()
            }
        } finally {
            if (borrowed == null) key.fill(0)
        }
    }

    override suspend fun loadTrash(vaultId: String, append: Boolean) {
        runBusy { trashManager.loadTrash(vaultId, append) }
    }

    override suspend fun restoreTrashItem(vaultId: String, fileId: String, newPath: String?) {
        runBusy { trashManager.restoreTrashItem(vaultId, fileId, newPath) }
    }

    override suspend fun emptyTrash(vaultId: String) {
        runBusy { trashManager.emptyTrash(vaultId) }
    }

    override suspend fun updatePolicy(vault: VaultDto, retentionDays: Int, maxVersions: Int) {
        runBusy { vaultKeyOps.updatePolicy(vault, retentionDays, maxVersions) }
    }

    override suspend fun deleteVault(vault: VaultDto) {
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            // DELETE /vaults/:id is step-up gated (requires login or
            // POST /auth/step-up within 600s). On 403 step_up_required,
            // flag stepUpRequired so the UI prompts for in-place
            // password verification; nothing local is torn down.
            try {
                client.deleteVault(vault.id)
            } catch (e: ApiException) {
                if (e.code == "step_up_required") {
                    update { it.copy(stepUpRequired = true) }
                    throw AppErrorException("err_step_up_required")
                }
                throw e
            } catch (e: AppErrorException) {
                if (e.key == "err_step_up_required") {
                    update { it.copy(stepUpRequired = true) }
                }
                throw e
            }
            update { it.copy(stepUpRequired = false) }
            stopBridge(vault.id)
            stopEngine(vault.id)
            vaultKeys.remove(vault.id)?.fill(0)
            vaultEngines.cancelFileRefresh(vault.id)
            currentAccountScope()?.let { secure.remove("vault_key:$it:${vault.id}") }
            secure.remove("vault_key_" + vault.id)
            secure.remove("vault_root_${vault.id}")
            // SAF binding goes with the vault; SAF files are never deleted.
            secure.remove(safUriKey(vault.id))
            saveUnlockedVaultIds(loadUnlockedVaultIds() - vault.id)
            // Clear every piece of per-vault state so nothing stale (files,
            // status, folder, selection, its event lines) survives deletion.
            update { s ->
                val open = s.openVaults.filterNot { it.id == vault.id }
                val nextActive = if (s.activeVaultId != vault.id) s.activeVaultId
                                 else open.firstOrNull()?.id
                s.copy(
                    openVaults = open,
                    activeVaultId = nextActive,
                    selectedVault = nextActive?.let { id -> open.firstOrNull { it.id == id } },
                    files = s.files.filterNot { it.vaultId == vault.id },
                    syncStatuses = s.syncStatuses - vault.id,
                    folderPaths = s.folderPaths - vault.id,
                    safFolders = s.safFolders - vault.id,
                    folderPath = nextActive?.let { id -> s.folderPaths[id] } ?: "",
                    syncStatus = nextActive?.let { id -> s.syncStatuses[id] } ?: "",
                    events = s.events.filterNot { it.startsWith("[" + vault.name + "] ") },
                    trashVaultId = s.trashVaultId?.takeIf { it != vault.id },
                    trashItems = if (s.trashVaultId == vault.id) emptyList() else s.trashItems,
                    trashHasMore = if (s.trashVaultId == vault.id) false else s.trashHasMore,
                    trashConflictFileId = if (s.trashVaultId == vault.id) null else s.trashConflictFileId,
                    trashStepUpRetryVaultId = s.trashStepUpRetryVaultId?.takeIf { it != vault.id },
                    phase = if (open.isEmpty() && s.phase == AppPhase.SYNC) AppPhase.VAULTS else s.phase,
                    selectedTab = if (open.isEmpty()) MainTab.SPACES else s.selectedTab
                )
            }
            refreshVaultsInternal(client)
            log("已删除 Vault: ${vault.name}")
        }
    }

    override suspend fun loadSessions(silent: Boolean) {
        if (authSessions.shouldSkipSilentSessionsRefresh(silent)) return
        runBusy(silent = silent) { authSessions.loadSessions() }
    }

    override suspend fun revokeSession(sessionId: String) {
        runBusy { authSessions.revokeSession(sessionId) }
    }

    override suspend fun retryVault(vaultId: String) {
        runBusy {
            clearPauseForExplicitOpen()
            val vault = _state.value.vaults.firstOrNull { it.id == vaultId }
                ?: throw AppErrorException("err_vault_not_found")
            val key = vaultKeys[vaultId] ?: loadVaultKey(vaultId)
                ?: throw AppErrorException("err_need_passphrase")
            openVaultInternal(vault, key, navigateToSync = false)
        }
    }

    override suspend fun logout() {
        runBusy { logoutInternal() }
    }

    private suspend fun logoutInternal() {
        stopAllBridges()
        stopAllEngines()
        vaultKeys.values.forEach { it.fill(0) }
        vaultKeys.clear()
        vaultEngines.cancelAllFileRefreshes()
        val client = api
        if (client != null) {
            try {
                client.logout()
            } catch (_: Exception) {
            }
        }
        // Logout must not leave unlock material behind for the next
        // account on this device: tokens, stored vault keys, the
        // unlocked list and the remembered email all go.
        clearPersistedTokens()
        clearStoredVaultKeys(currentAccountScope(), loadUnlockedVaultIds())
        secure.remove("email")
        secure.remove("user_id")
        userId = null
        accountScope = null
        update {
            it.copy(
                phase = AppPhase.AUTH,
                selectedTab = MainTab.SPACES,
                email = "",
                vaults = emptyList(),
                selectedVault = null,
                openVaults = emptyList(),
                activeVaultId = null,
                folderPath = "",
                folderPaths = emptyMap(),
                // SAF bindings persist on disk and reload at next login;
                // the session pause ends with the session.
                safFolders = emptyMap(),
                syncPaused = false,
                files = emptyList(),
                sessions = emptyList(),
                syncStatus = "",
                syncStatuses = emptyMap(),
                events = emptyList(),
                unlockedVaultIds = emptySet(),
                offline = false,
                userId = "",
                pendingRecoveryKey = null,
                vaultKeyInfo = emptyMap(),
                deletedVaultIds = emptySet(),
                stepUpRequired = false,
                quotaExceeded = false,
                trashVaultId = null,
                trashItems = emptyList(),
                trashHasMore = false,
                trashConflictFileId = null,
                trashStepUpRetryVaultId = null
            )
        }
        // Stop the background service without touching the user's
        // background-sync / boot toggles; login re-mirrors unpaused.
        notifyBackgroundSettings(pausedOverride = true)
    }

    override suspend fun lockVaults() {
        runBusy {
            stopAllBridges()
            stopAllEngines()
            vaultKeys.values.forEach { it.fill(0) }
            vaultKeys.clear()
            vaultEngines.cancelAllFileRefreshes()
            // Keep the login session; drop every locally stored vault key
            // so reopening a space requires the master passphrase again.
            clearStoredVaultKeys(currentAccountScope(), loadUnlockedVaultIds())
            update {
                it.copy(
                    phase = AppPhase.VAULTS,
                    selectedTab = MainTab.SPACES,
                    selectedVault = null,
                    openVaults = emptyList(),
                    activeVaultId = null,
                    folderPath = "",
                    files = emptyList(),
                    syncStatus = "",
                    syncStatuses = emptyMap(),
                    unlockedVaultIds = emptySet(),
                    // Session pause ends; SAF bindings stay (they are
                    // folder settings, not key material).
                    syncPaused = false,
                    error = null,
                    trashVaultId = null,
                    trashItems = emptyList(),
                    trashHasMore = false,
                    trashConflictFileId = null,
                    trashStepUpRetryVaultId = null
                )
            }
            // Stop the background service without touching the user's
            // toggles; unlocking/opening a space re-mirrors unpaused.
            notifyBackgroundSettings(pausedOverride = true)
            log("已锁定：本机保存的 Vault 密钥已清除，重新打开空间需输入主口令")
        }
    }

    override fun setRequirePassphraseOnStart(enabled: Boolean) {
        update { it.copy(requirePassphraseOnStart = enabled) }
        settingsScope.launch {
            try {
                secure.put("require_passphrase_on_start", if (enabled) "1" else "0")
                if (enabled) {
                    // Enabling must not leave previously stored keys behind.
                    clearStoredVaultKeys(currentAccountScope(), loadUnlockedVaultIds())
                    update { it.copy(unlockedVaultIds = emptySet()) }
                }
            } catch (e: Exception) {
                log("保存启动口令设置失败: ${e::class.simpleName}")
            }
        }
    }

    override fun setLanguage(lang: String) {
        val normalized = lang.lowercase()
        if (normalized != "zh" && normalized != "en") return
        update { it.copy(language = normalized) }
        // Serialized: rapid toggles land on disk in tap order, last wins.
        settingsScope.launch {
            try {
                secure.put("language", normalized)
            } catch (e: Exception) {
                log("保存语言设置失败: ${e::class.simpleName}")
            }
        }
    }

    override suspend fun renameVault(vault: VaultDto, newName: String) {
        val name = newName.trim()
        if (name == vault.name) return
        if (name.isEmpty()) {
            update { it.copy(error = errorKey("err_name_empty")) }
            return
        }
        runBusy { vaultKeyOps.renameVault(vault, name) }
    }

    override suspend fun setSafFolder(vaultId: String, treeUri: String?) {
        runBusy { vaultEngines.setSafFolder(vaultId, treeUri) }
    }

    override fun setBackgroundSyncEnabled(enabled: Boolean) {
        update { it.copy(backgroundSyncEnabled = enabled) }
        // Persist first, then mirror to the platform, on the serialized
        // settings thread so rapid toggles land in tap order.
        settingsScope.launch {
            try {
                secure.put("background_sync_enabled", if (enabled) "1" else "0")
            } catch (e: Exception) {
                log("保存后台同步设置失败: ${e::class.simpleName}")
            }
            notifyBackgroundSettings()
            if (enabled) {
                refreshBackgroundServiceIfEnabled()
                // Start syncing unlocked spaces right away instead of
                // waiting for the service's own ensure call.
                actionScope.launch { ensureBackgroundSync() }
            }
        }
    }

    override fun setBootStartEnabled(enabled: Boolean) {
        update { it.copy(bootStartEnabled = enabled) }
        settingsScope.launch {
            try {
                secure.put("boot_start_enabled", if (enabled) "1" else "0")
            } catch (e: Exception) {
                log("保存开机自启设置失败: ${e::class.simpleName}")
            }
            notifyBackgroundSettings()
        }
    }

    override suspend fun forceFullResync(vaultId: String) {
        if (_state.value.busy) return
        if (_state.value.syncPaused) {
            log("同步已暂停，未执行全量校准")
            return
        }
        if (!vaultEngines.isRunning(vaultId)) return
        runBusy { vaultEngines.forceFullResyncBody(vaultId) }
    }

    override fun syncNow() = vaultEngines.syncNow()

    override fun setSyncPaused(paused: Boolean) = vaultEngines.setSyncPaused(paused)

    override suspend fun ensureBackgroundSync() = vaultEngines.ensureBackgroundSync()

    private fun apiErrorKey(e: ApiException): String = AppErrorMapper.apiErrorKey(e)

    /**
     * Runs a foreground action on [actionScope]. [AppState.busyCount] is
     * incremented/decremented per action (derived `busy`), so overlapping
     * actions cannot clear each other's busy state. Silent actions
     * (tab-switch refreshes) neither lock the UI nor surface errors.
     */
    private suspend fun runBusy(silent: Boolean = false, block: suspend () -> Unit) {
        if (!silent) {
            update { it.copy(busyCount = it.busyCount + 1, error = null) }
        }
        val job = actionScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (_: CancellationException) {
                // Action-scope cancellation only happens on controller teardown.
            } catch (e: AppErrorException) {
                if (!silent) update {
                    it.copy(
                        error = errorKey(e.key, e.arg),
                        stepUpRequired = it.stepUpRequired || e.key == "err_step_up_required"
                    )
                }
            } catch (e: ApiException) {
                if (!silent) {
                    val arg = AppErrorMapper.apiErrorArg(e)
                    update {
                        it.copy(
                            error = errorKey(apiErrorKey(e), arg),
                            quotaExceeded = it.quotaExceeded || e.code == "quota_exceeded",
                            stepUpRequired = it.stepUpRequired || e.code == "step_up_required"
                        )
                    }
                }
            } catch (e: ServerUrlException) {
                if (!silent) update {
                    it.copy(
                        error = if (e.code == ServerUrlError.HTTPS_REQUIRED)
                            "server_url_https_required" else "server_url_invalid"
                    )
                }
            } catch (e: CryptoException) {
                // Wrong passphrase and a corrupted envelope are deliberately
                // indistinguishable; say exactly that, nothing more.
                if (!silent) update { it.copy(error = errorKey("err_unlock_failed")) }
            } catch (e: SecureStoreException) {
                if (!silent) update { it.copy(error = errorKey("err_secure_store")) }
            } catch (e: Exception) {
                if (!silent) {
                    // Raw exception text is unlocalized and may carry server
                    // / OS detail; log the type for diagnosis, show generic.
                    log("操作失败: ${e::class.simpleName}")
                    update { it.copy(error = errorKey("err_generic")) }
                }
            }
        }
        if (!silent) {
            // Fires even if the job was cancelled before it started, so the
            // count can never leak.
            job.invokeOnCompletion {
                update { it.copy(busyCount = (it.busyCount - 1).coerceAtLeast(0)) }
            }
        }
        try {
            job.join()
        } catch (_: CancellationException) {
            // The caller (UI rememberCoroutineScope) died mid-action; the work keeps
            // running on actionScope, so swallow the join cancellation here.
        }
    }

    private fun jwtSubject(accessToken: String?): String? = AppErrorMapper.jwtSubject(accessToken)

    private companion object {
        const val SILENT_REFRESH_DEBOUNCE_MS = 5_000L
    }
}
