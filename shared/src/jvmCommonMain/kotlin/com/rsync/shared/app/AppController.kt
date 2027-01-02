package com.rsync.shared.app

import com.rsync.shared.crypto.Base64Url
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.KeyEnvelopeDto
import com.rsync.shared.crypto.RecoveryKey
import com.rsync.shared.db.LocalSyncState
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
import com.rsync.shared.protocol.PurgeRequest
import com.rsync.shared.protocol.PurgeResponse
import com.rsync.shared.protocol.RestoreRequest
import com.rsync.shared.protocol.SessionDto
import com.rsync.shared.protocol.VaultDto
import com.rsync.shared.protocol.newDeviceId
import com.rsync.shared.platform.onBackgroundSyncSettingsChanged
import com.rsync.shared.platform.refreshBackgroundSyncService
import com.rsync.shared.sync.SafBridge
import com.rsync.shared.sync.SyncEngine
import com.rsync.shared.sync.createSafBridge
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
import java.security.MessageDigest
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
    // One engine per concurrently synced vault; keys are kept in memory for retry.
    private val engines = ConcurrentHashMap<String, SyncEngine>()
    // Android SAF mirror bridge per vault with a bound SAF folder (the
    // engine still syncs the private mirror; the bridge reconciles it
    // with the user-picked SAF tree). Always empty on desktop.
    private val bridges = ConcurrentHashMap<String, SafBridge>()
    // Per-vault sync activity by source, mirrored into
    // AppState.syncingVaultIds (the FGS notification's authoritative
    // "syncing" signal). Engine counts arrive via callback, bridge
    // state via a collected StateFlow; both identity-checked so a
    // stopped predecessor cannot clear its successor's activity.
    private val engineActivityCounts = ConcurrentHashMap<String, Int>()
    private val bridgeActivity = ConcurrentHashMap<String, Boolean>()
    private val bridgeActivityJobs = ConcurrentHashMap<String, Job>()
    private val vaultKeys = ConcurrentHashMap<String, ByteArray>()

    private val closed = AtomicBoolean(false)
    private val sessionRevokedHandling = AtomicBoolean(false)
    private val initializing = AtomicBoolean(false)
    /** True once an initialize() run completed (any outcome). */
    private val initializedOnce = AtomicBoolean(false)
    // Serializes vault opens (UI, resume-after-pause, background ensure,
    // SAF rebind) so two paths can never start two engines/bridges for
    // the same vault at once. Never held while calling platform hooks.
    private val openMutex = Mutex()
    /** Coalesces concurrent ensureBackgroundSync() calls. */
    private val ensureMutex = Mutex()

    // Actions run on a controller-owned scope so that UI composables leaving the
    // composition (phase transitions cancel rememberCoroutineScope) cannot abort
    // long-running work such as engine startup or token persistence.
    private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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

    // Public-config fetch coalescing: one in-flight fetch per address,
    // stale results for an address the user has since edited away are
    // dropped by comparing against the address captured at fetch start.
    private val configFetchMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile
    private var configFetchedFor: String? = null
    /** When [configFetchedFor]'s config was fetched; TTL-gated reuse. */
    @Volatile
    private var configFetchedAtMs: Long = 0L

    // Coalesced file-list refreshes per vault (see scheduleFileListRefresh).
    private val fileRefreshJobs = ConcurrentHashMap<String, Job>()

    // Silent (tab-switch) refresh debounce timestamps.
    @Volatile
    private var lastVaultRefreshAtMs = 0L
    @Volatile
    private var lastSessionsRefreshAtMs = 0L

    /** Atomic CAS update; safe from engine/WS threads racing the UI. */
    private fun update(block: (AppState) -> AppState) {
        _state.update(block)
    }

    // ---- Android SAF bridge / background-sync helpers -------------------
    // The platform halves live behind expect/actual contracts
    // (sync/SafBridge.kt, platform/BackgroundSyncHook.kt): desktop
    // createSafBridge returns null and the hooks are no-ops, so every
    // call site below is platform-agnostic.

    private fun safUriKey(vaultId: String): String = "vault_saf_uri_$vaultId"

    /** Republishes the union of engine/bridge activity into state. */
    private fun publishSyncingVaults() {
        val syncing = engineActivityCounts.filterValues { it > 0 }.keys +
            bridgeActivity.filterValues { it }.keys
        update { state ->
            if (state.syncingVaultIds == syncing) state
            else state.copy(syncingVaultIds = syncing)
        }
    }

    private fun clearEngineActivity(vaultId: String) {
        if (engineActivityCounts.remove(vaultId) != null) publishSyncingVaults()
    }

    private fun clearBridgeActivity(vaultId: String) {
        bridgeActivityJobs.remove(vaultId)?.cancel()
        if (bridgeActivity.remove(vaultId) != null) publishSyncingVaults()
    }

    /** Stops and drops the SAF bridge of [vaultId], if any. Files stay put. */
    private fun stopBridge(vaultId: String) {
        bridges.remove(vaultId)?.let { runCatching { it.stop() } }
        clearBridgeActivity(vaultId)
    }

    private fun stopAllBridges() {
        bridges.values.forEach { runCatching { it.stop() } }
        bridges.clear()
        bridgeActivityJobs.values.forEach { it.cancel() }
        bridgeActivityJobs.clear()
        if (bridgeActivity.isNotEmpty()) {
            bridgeActivity.clear()
            publishSyncingVaults()
        }
    }

    /** Stops and drops the engine of [vaultId]; true if one was running. */
    private fun stopEngine(vaultId: String): Boolean {
        val engine = engines.remove(vaultId) ?: run {
            clearEngineActivity(vaultId)
            return false
        }
        runCatching { engine.stop() }
        clearEngineActivity(vaultId)
        return true
    }

    private fun stopAllEngines() {
        engines.values.forEach { runCatching { it.stop() } }
        engines.clear()
        if (engineActivityCounts.isNotEmpty()) {
            engineActivityCounts.clear()
            publishSyncingVaults()
        }
    }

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

    /** SAF tree URIs persisted for [vaultIds], as the state map shape. */
    private suspend fun loadSafFolders(vaultIds: Collection<String>): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (id in vaultIds) {
            secure.get(safUriKey(id))?.takeIf { it.isNotBlank() }?.let { result[id] = it }
        }
        return result
    }

    /** Private mirror root for [vaultId] (saved root or the default). */
    private suspend fun mirrorRootPath(vaultId: String): String {
        secure.get("vault_root_$vaultId")?.let { return it }
        val home = System.getProperty("user.home") ?: "."
        return File(home, "RsyncVaults/$vaultId").absolutePath
    }

    /**
     * Forwards one SAF bridge event into state: always into the event
     * stream (except the periodic `saf_synced` heartbeat, which would
     * flood it), and `saf_*` problems additionally as a localized
     * warning banner (`err_warn_saf_*`). Bridge detail after ':' (a
     * path, a count) stays in the event line, never in the banner.
     */
    private fun onSafEvent(vault: VaultDto, event: String) {
        val head = event.substringBefore(':')
        val warningKey = when (head) {
            "saf_permission_lost" -> "err_warn_saf_permission_lost"
            "saf_unavailable" -> "err_warn_saf_unavailable"
            "saf_mass_delete_guard" -> "err_warn_saf_mass_delete_guard"
            "saf_conflict" -> "err_warn_saf_conflict"
            "saf_synced" -> null
            else -> if (head.startsWith("saf_")) "err_warn_saf" else null
        }
        if (warningKey == null && head == "saf_synced") return
        val tagged = ("[" + vault.name + "] " + event)
            .let { if (it.length > 240) it.take(237) + "..." else it }
        update { s ->
            s.copy(
                events = (listOf(tagged) + s.events).take(50),
                error = warningKey?.let { errorKey(it, vault.name) } ?: s.error
            )
        }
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
            engines[vaultId] == null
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
        fileRefreshJobs.remove(vaultId)?.cancel()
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
            } catch (_: Exception) {
            }
        }
    }

    private fun accountScopeFor(email: String, origin: String): String? {
        val normalized = email.trim().lowercase()
        if (normalized.isEmpty() || origin.isBlank()) return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((origin + "\n" + normalized).encodeToByteArray())
        return Base64Url.encode(digest).take(22)
    }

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
        fileRefreshJobs.values.forEach { it.cancel() }
        fileRefreshJobs.clear()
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

    override suspend fun initialize() {
        if (closed.get()) return
        // Idempotent once a run has completed with a live client: on
        // Android the controller is a process singleton shared with the
        // background service, so Activity recreation re-calling
        // initialize() must not stop engines/bridges or wipe keys.
        // Only re-mirror the background settings. The offline state is
        // the exception — re-running is its retry path — as is a run
        // that never produced a client (local init failure).
        if (initializedOnce.get() && api != null && !_state.value.offline) {
            val s = _state.value
            notifyBackgroundSettings(
                pausedOverride = s.syncPaused ||
                    (s.phase == AppPhase.AUTH && !s.offline)
            )
            return
        }
        // Offline-retry double taps / recreation must not race two inits.
        if (!initializing.compareAndSet(false, true)) return
        var completed = false
        try {
        withContext(Dispatchers.IO) {
            try {
                E2eeEngine.ensureInitialized()
                // Re-running initialize() is the offline-retry path: drop any
                // previous engines/client first so nothing is duplicated.
                // The db instance is reused (Room allows one per file).
                stopAllBridges()
                stopAllEngines()
                vaultKeys.values.forEach { it.fill(0) }
                vaultKeys.clear()
                runCatching { api?.close() }
                api = null
                if (closed.get()) return@withContext
                if (db == null) db = openSyncDatabase(databasePath)
                val storedBaseUrl = secure.get("base_url")
                val rawBaseUrl = storedBaseUrl ?: "http://127.0.0.1:8787"
                val deviceId = secure.get("device_id") ?: newDeviceId().also {
                    secure.put("device_id", it)
                }
                val requirePassphrase = secure.get("require_passphrase_on_start") == "1"
                val language = secure.get("language")?.takeIf { it == "zh" || it == "en" } ?: "zh"
                // Background-sync toggles: publish into state immediately
                // (every later copy{} in this init preserves them) and
                // mirror to the platform hook once init completes, so the
                // Android prefs/FGS never run on stale values. Idempotent:
                // re-running initialize() re-reads and re-mirrors.
                val backgroundSync = secure.get("background_sync_enabled") == "1"
                val bootStart = secure.get("boot_start_enabled") == "1"
                update {
                    it.copy(
                        backgroundSyncEnabled = backgroundSync,
                        bootStartEnabled = bootStart
                    )
                }
                val storedEmail = (secure.get("email") ?: "").trim()
                // A stored address that is no longer acceptable (e.g. a
                // remote http:// saved by an older build) must not receive
                // the stored tokens: purge them and let the user fix the
                // address on the auth screen instead of silently using it.
                // Account-scoped vault keys are left in place: they cannot
                // be read back without a matching login.
                val validated = try {
                    validateServerBaseUrl(rawBaseUrl)
                } catch (e: ServerUrlException) {
                    clearPersistedTokens()
                    accountScope = null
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
                val client = wireClient(ApiClient(baseUrl))
                var authError: String? = null
                var authEmail = storedEmail
                if (access != null && refresh != null) {
                    val storedOrigin = secure.get("token_origin")
                    val boundOrigin = when {
                        // Legacy install: tokens were stored before origin
                        // binding existed. Bind them to the currently stored
                        // base_url rather than logging everyone out; from
                        // now on the binding is recorded and enforced.
                        storedOrigin.isNullOrBlank() -> validated.origin.also {
                            secure.put("token_origin", it)
                        }
                        else -> serverOriginOrNull(storedOrigin)
                    }
                    if (boundOrigin != validated.origin) {
                        // Tokens belong to a different server: clear them
                        // (and that account's stored vault keys) without
                        // ever sending them to this origin.
                        clearPersistedTokens()
                        accountScopeFor(storedEmail, boundOrigin ?: "")?.let { scope ->
                            clearStoredVaultKeys(scope, loadUnlockedVaultIds(scope))
                        }
                        secure.remove("email")
                        secure.remove("user_id")
                        userId = null
                        accountScope = null
                        authEmail = ""
                        authError = "err_server_changed"
                    } else {
                        accountScope = accountScopeFor(storedEmail, validated.origin)
                        userId = secure.get("user_id")?.takeIf { it.isNotBlank() }
                            ?: jwtSubject(access)?.also { secure.put("user_id", it) }
                        // Same-account upgrade path: move pre-scoping
                        // vault_ids/vault_key_* under this account so the
                        // no-passphrase restart experience is preserved.
                        accountScope?.let { migrateLegacyVaultKeys(it) }
                        client.loadTokens(StoredTokens(access, refresh, sessionId, validated.origin))
                        api = client
                        try {
                            val dash = client.dashboard()
                            if (closed.get()) {
                                // UI was recreated mid-init; do not leak
                                // this client into the dead controller.
                                client.close()
                                return@withContext
                            }
                            val unlocked = loadUnlockedVaultIds()
                            val safFolders = loadSafFolders(dash.vaults.map { it.id })
                            sessionRevokedHandling.set(false)
                            update {
                                it.copy(
                                    phase = AppPhase.VAULTS,
                                    selectedTab = MainTab.SPACES,
                                    baseUrl = baseUrl,
                                    deviceId = deviceId,
                                    email = storedEmail,
                                    language = language,
                                    userId = userId ?: "",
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
                                // Session is really gone: clear tokens,
                                // stored vault keys and email, like logout.
                                client.clearTokens()
                                clearPersistedTokens()
                                accountScope?.let { scope ->
                                    clearStoredVaultKeys(scope, loadUnlockedVaultIds(scope))
                                }
                                secure.remove("email")
                                secure.remove("user_id")
                                userId = null
                                accountScope = null
                                authEmail = ""
                                authError = "err_session_expired"
                            } else {
                                enterOffline(baseUrl, deviceId, storedEmail, language, e)
                                return@withContext
                            }
                        } catch (e: Exception) {
                            // Network failure / timeout / decode error: keep
                            // the tokens and offer a retry instead of
                            // forcing a fresh login on a flaky connection.
                            enterOffline(baseUrl, deviceId, storedEmail, language, e)
                            return@withContext
                        }
                    }
                } else if (access != null || refresh != null || sessionId != null) {
                    // Incomplete token set cannot be used; do not keep it.
                    clearPersistedTokens()
                    accountScope = null
                } else {
                    accountScope = null
                }
                api = client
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
                // Local failures (secure store, db) must not destroy a
                // stored session either; surface and let the user retry.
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
            if (completed && !closed.get()) {
                initializedOnce.set(true)
                // Mirror the loaded toggles to the platform (Android
                // prefs + FGS). Definitely logged out (AUTH, not the
                // offline-with-session state) mirrors paused=true so a
                // leftover service stops; the toggles themselves are
                // untouched and login re-mirrors paused=syncPaused.
                val s = _state.value
                notifyBackgroundSettings(
                    pausedOverride = s.syncPaused ||
                        (s.phase == AppPhase.AUTH && !s.offline)
                )
            }
        }
    }

    /** Stored session kept, server unreachable: AUTH phase + offline flag + retry. */
    private suspend fun enterOffline(
        baseUrl: String,
        deviceId: String,
        email: String,
        language: String,
        cause: Exception
    ) {
        val unlocked = loadUnlockedVaultIds()
        update {
            it.copy(
                phase = AppPhase.AUTH,
                baseUrl = baseUrl,
                deviceId = deviceId,
                email = email,
                language = language,
                unlockedVaultIds = unlocked,
                offline = true,
                // Cause detail stays out of the banner (unlocalized OS /
                // server text); the offline flag + retry carry the meaning.
                error = "err_offline"
            )
        }
    }

    private suspend fun loadUnlockedVaultIds(scope: String? = currentAccountScope()): Set<String> {
        if (scope == null) return emptySet()
        val raw = secure.get("vault_ids:$scope") ?: return emptySet()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    private suspend fun saveUnlockedVaultIds(ids: Set<String>) {
        val scope = currentAccountScope()
        if (scope != null) secure.put("vault_ids:$scope", ids.joinToString(","))
        update { it.copy(unlockedVaultIds = ids) }
    }

    /**
     * Moves pre-account-scoping keys (vault_ids / vault_key_<id>) under
     * [scope]. Only called when a stored session for that account exists,
     * i.e. this is the same account restarting after an upgrade.
     */
    private suspend fun migrateLegacyVaultKeys(scope: String) {
        if (secure.get("vault_ids:$scope") != null) return
        val legacyRaw = secure.get("vault_ids") ?: return
        val ids = legacyRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        for (id in ids) {
            secure.get("vault_key_$id")?.let { secure.put("vault_key:$scope:$id", it) }
            secure.remove("vault_key_$id")
        }
        secure.put("vault_ids:$scope", ids.joinToString(","))
        secure.remove("vault_ids")
    }

    /** Deletes stored vault keys + unlocked list for [scope] (and any legacy copies). */
    private suspend fun clearStoredVaultKeys(scope: String?, knownVaultIds: Collection<String>) {
        val ids = (knownVaultIds + _state.value.vaults.map { it.id } +
            _state.value.openVaults.map { it.id }).toSet()
        for (id in ids) {
            if (scope != null) secure.remove("vault_key:$scope:$id")
            secure.remove("vault_key_$id")
        }
        if (scope != null) secure.remove("vault_ids:$scope")
        secure.remove("vault_ids")
    }

    private suspend fun persistTokens(t: StoredTokens) {
        if (t.accessToken != null) secure.put("access_token", t.accessToken) else secure.remove("access_token")
        if (t.refreshToken != null) secure.put("refresh_token", t.refreshToken) else secure.remove("refresh_token")
        if (t.sessionId != null) secure.put("session_id", t.sessionId) else secure.remove("session_id")
        // Record which origin issued the tokens alongside them.
        if (t.origin != null) secure.put("token_origin", t.origin) else secure.remove("token_origin")
    }

    override fun setBaseUrl(url: String) {
        // Keep the raw text while typing (normalizing here would eat the
        // slashes of "https://"); it is validated on login/register and
        // inline in the auth UI. A config fetched for a different
        // normalized address no longer describes this form: mark it
        // unknown so a stale site key is never rendered for a new server
        // (the UI refetches once typing settles).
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

    override suspend fun refreshServerConfig() {
        if (closed.get()) return
        val validated = try {
            validateServerBaseUrl(_state.value.baseUrl)
        } catch (_: ServerUrlException) {
            return // Inline URL error in the UI carries this; nothing to fetch.
        }
        val target = validated.normalizedUrl
        // Config is cached per address only within the TTL: the
        // protocol says not to cache it long-term (deployer may rotate
        // the site key / toggle email verification), and login/register
        // failures invalidate it immediately. An address change always
        // refetches (setBaseUrl resets the status).
        fun cacheFresh(): Boolean =
            _state.value.serverConfigStatus == ServerConfigStatus.LOADED &&
                isServerConfigFresh(
                    configFetchedFor, configFetchedAtMs, target,
                    System.currentTimeMillis()
                )
        if (cacheFresh()) return
        configFetchMutex.lock()
        try {
            if (cacheFresh()) return
            val hadLoadedForTarget =
                _state.value.serverConfigStatus == ServerConfigStatus.LOADED &&
                    _state.value.serverConfigBaseUrl == target
            if (!hadLoadedForTarget) {
                update {
                    it.copy(
                        serverConfigStatus = ServerConfigStatus.LOADING,
                        serverConfigBaseUrl = target
                    )
                }
            }
            // Throwaway client: fetching public config must not disturb
            // the session client or clear tokens while the user is only
            // exploring an address. fetchServerConfig sends no auth.
            val probe = ApiClient(target)
            try {
                val config = withContext(Dispatchers.IO) { probe.fetchServerConfig() }
                configFetchedFor = target
                configFetchedAtMs = System.currentTimeMillis()
                update { state ->
                    // Drop the result if the form moved to another server
                    // while the fetch was in flight.
                    val current = try {
                        validateServerBaseUrl(state.baseUrl).normalizedUrl
                    } catch (_: ServerUrlException) {
                        null
                    }
                    if (current != target) {
                        state
                    } else {
                        // A present-but-malformed site key must not be
                        // read as "Turnstile off": degrade to manual.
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
                // Offline or an older server without /config: degrade to
                // the manual-token flow instead of guessing Turnstile is
                // off. Not cached, so a later retry can succeed. When a
                // TTL refresh of an already-loaded config fails, keep
                // the previous config (still marked stale, so the next
                // attempt retries) instead of dropping the widget.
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

    /**
     * Token for a login/register submit: the widget/manual token when one
     * was obtained, the placeholder when the server reported no site
     * key, otherwise one config fetch attempt and then a hard error —
     * never an empty token (the server rejects those unconditionally).
     */
    /**
     * A failed login/register invalidates the cached server config and
     * refetches it: the failure may be a rotated Turnstile site key or
     * a toggled email-verification flag, and the next submit must not
     * reuse the stale config. Best-effort — the original auth error is
     * what the user sees.
     */
    private suspend fun invalidateServerConfigAfterAuthFailure() {
        configFetchedAtMs = 0L
        try {
            refreshServerConfig()
        } catch (_: Exception) {
        }
    }

    private suspend fun resolveSubmitTurnstileToken(entered: String): String {
        resolveTurnstileToken(
            entered, _state.value.serverConfigStatus, _state.value.turnstileSiteKey
        )?.let { return it }
        refreshServerConfig()
        return resolveTurnstileToken(
            entered, _state.value.serverConfigStatus, _state.value.turnstileSiteKey
        ) ?: throw AppErrorException("err_turnstile_required")
    }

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
        runBusy {
            val token = resolveSubmitTurnstileToken(turnstileToken)
            // Remember whose stored keys are on disk before switching, so a
            // different account signing in cannot inherit them.
            val previousScope = accountScopeFor(
                secure.get("email") ?: "",
                secure.get("token_origin")?.let { serverOriginOrNull(it) } ?: ""
            )
            val client = ensureClient()
            val resp = try {
                client.login(
                    email = email.trim(),
                    password = password,
                    turnstileToken = token,
                    deviceId = _state.value.deviceId,
                    deviceName = deviceName.ifBlank { "rsync " + platformName() }
                )
            } catch (e: ApiException) {
                invalidateServerConfigAfterAuthFailure()
                throw e
            }
            // Token writes are queued asynchronously; land them before the
            // (possibly new) server address/email so a crash cannot pair
            // new tokens with the old origin binding.
            flushTokenPersistence()
            secure.put("base_url", client.baseUrl)
            secure.put("email", resp.user.email)
            secure.put("user_id", resp.user.id)
            userId = resp.user.id
            val newScope = accountScopeFor(resp.user.email, client.origin)
            if (previousScope != null && previousScope != newScope) {
                clearStoredVaultKeys(previousScope, loadUnlockedVaultIds(previousScope))
            }
            accountScope = newScope
            sessionRevokedHandling.set(false)
            update {
                it.copy(
                    email = resp.user.email, userId = resp.user.id, offline = false,
                    authNotice = null, deletedVaultIds = emptySet(),
                    stepUpRequired = false, quotaExceeded = false
                )
            }
            refreshVaultsInternal(client)
            update { it.copy(phase = AppPhase.VAULTS, selectedTab = MainTab.SPACES, offline = false) }
            // A fresh session un-stops the background service that
            // lock/logout/initialize mirrored as paused.
            refreshBackgroundServiceIfEnabled()
        }
    }

    override suspend fun register(email: String, password: String, turnstileToken: String, deviceName: String) {
        runBusy {
            val token = resolveSubmitTurnstileToken(turnstileToken)
            // Remember whose stored keys are on disk before switching, so a
            // different account signing in cannot inherit them.
            val previousScope = accountScopeFor(
                secure.get("email") ?: "",
                secure.get("token_origin")?.let { serverOriginOrNull(it) } ?: ""
            )
            val client = ensureClient()
            val outcome = try {
                client.register(
                    email = email.trim(),
                    password = password,
                    turnstileToken = token,
                    deviceId = _state.value.deviceId,
                    deviceName = deviceName.ifBlank { "rsync " + platformName() }
                )
            } catch (e: ApiException) {
                invalidateServerConfigAfterAuthFailure()
                throw e
            }
            if (outcome is RegisterOutcome.VerificationRequired) {
                // Account created, no session until the email link is
                // clicked. Remember address+email for the sign-in that
                // follows verification; store no tokens/user id.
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
                return@runBusy
            }
            val resp = (outcome as RegisterOutcome.Authenticated).auth
            // Token writes are queued asynchronously; land them before the
            // (possibly new) server address/email so a crash cannot pair
            // new tokens with the old origin binding.
            flushTokenPersistence()
            secure.put("base_url", client.baseUrl)
            secure.put("email", resp.user.email)
            secure.put("user_id", resp.user.id)
            userId = resp.user.id
            val newScope = accountScopeFor(resp.user.email, client.origin)
            if (previousScope != null && previousScope != newScope) {
                clearStoredVaultKeys(previousScope, loadUnlockedVaultIds(previousScope))
            }
            accountScope = newScope
            sessionRevokedHandling.set(false)
            update {
                it.copy(
                    email = resp.user.email, userId = resp.user.id, offline = false,
                    authNotice = null, deletedVaultIds = emptySet(),
                    stepUpRequired = false, quotaExceeded = false
                )
            }
            refreshVaultsInternal(client)
            update { it.copy(phase = AppPhase.VAULTS, selectedTab = MainTab.SPACES, offline = false) }
            // A fresh session un-stops the background service that
            // lock/logout/initialize mirrored as paused.
            refreshBackgroundServiceIfEnabled()
        }
    }

    override suspend fun resendVerificationEmail(email: String) {
        runBusy {
            val trimmed = email.trim()
            if (trimmed.isEmpty()) throw AppErrorException("err_email_required")
            // Same client/address handling as login: a changed server
            // address clears the old server's tokens before any request.
            val client = ensureClient()
            client.resendVerificationEmail(trimmed)
            // The endpoint always answers generic success; the notice is
            // worded conditionally and must not imply the account exists.
            update { it.copy(authNotice = "auth_resend_sent", offline = false) }
        }
    }

    override suspend fun forgotPassword(email: String, turnstileToken: String) {
        runBusy {
            val trimmed = email.trim()
            if (trimmed.isEmpty()) throw AppErrorException("err_email_required")
            val token = resolveSubmitTurnstileToken(turnstileToken)
            val client = ensureClient()
            client.forgotPassword(trimmed, token)
            update { it.copy(authNotice = "auth_forgot_sent", offline = false) }
        }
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
        runBusy {
            if (passphrase.length < 8) throw AppErrorException("err_passphrase_too_short")
            val client = api ?: throw AppErrorException("err_not_logged_in")
            val created = keyEnvelopeService(client).createVault(
                name.trim().ifEmpty { "我的 Vault" }, passphrase
            )
            try {
                storeVaultKey(created.vault.id, created.vaultKey)
            } finally {
                created.vaultKey.fill(0)
            }
            noteVaultKeyInfo(created.vault.id, created.keyVersion, created.recoveryEnrolled)
            update {
                it.copy(
                    pendingRecoveryKey = PendingRecoveryKey(
                        vaultId = created.vault.id,
                        displayKey = created.recoveryKeyDisplay,
                        enrolled = created.recoveryEnrolled,
                        keyVersion = created.keyVersion,
                        warningKey = created.warningKey
                    ),
                    // Degradation (recovery not enrolled / still v1) must be
                    // visible even before the UI renders the key dialog.
                    error = created.warningKey?.let { w -> errorKey(w) } ?: it.error
                )
            }
            refreshVaultsInternal(client)
            log("已创建 Vault: ${created.vault.name} (key_version=${created.keyVersion})")
            result = CreatedVaultInfo(
                vault = created.vault,
                recoveryKeyDisplay = created.recoveryKeyDisplay,
                recoveryEnrolled = created.recoveryEnrolled,
                keyVersion = created.keyVersion,
                warningKey = created.warningKey
            )
        }
        return result
    }

    override fun acknowledgeRecoveryKey(vaultId: String) {
        update {
            if (it.pendingRecoveryKey?.vaultId == vaultId) {
                it.copy(pendingRecoveryKey = null)
            } else {
                it
            }
        }
    }

    override suspend fun unlockAndOpen(vault: VaultDto, passphrase: String) {
        runBusy {
            clearPauseForExplicitOpen()
            val client = api ?: throw AppErrorException("err_not_logged_in")
            // Unlocks and, for v1 / carried-over wraps, best-effort rotates
            // to a fresh AAD-bound envelope; upgrade failure is a warning,
            // never a blocked unlock.
            val outcome = keyEnvelopeService(client).unlockAndUpgrade(vault.id, passphrase)
            storeVaultKey(vault.id, outcome.vaultKey)
            noteVaultKeyInfo(vault.id, outcome.keyVersion, outcome.hasRecoveryEnvelope)
            openVaultInternal(vault, outcome.vaultKey)
            outcome.upgradeWarningKey?.let { warning ->
                update { it.copy(error = errorKey(warning)) }
                log("密钥信封升级未完成，下次解锁重试: ${vault.name}")
            }
        }
    }

    override suspend fun recoverWithRecoveryKey(
        vaultId: String,
        recoveryKey: String,
        newPassphrase: String
    ) {
        runBusy {
            if (newPassphrase.length < 8) throw AppErrorException("err_passphrase_too_short")
            val client = api ?: throw AppErrorException("err_not_logged_in")
            val recovered = keyEnvelopeService(client)
                .recoverWithRecoveryKey(vaultId, recoveryKey, newPassphrase)
            try {
                storeVaultKey(vaultId, recovered.vaultKey)
            } finally {
                recovered.vaultKey.fill(0)
            }
            noteVaultKeyInfo(vaultId, recovered.keyVersion, hasRecovery = true)
            refreshVaultsInternal(client)
            log("已用恢复密钥重置主口令: $vaultId")
        }
    }

    override suspend fun enrollRecoveryKey(vaultId: String, passphrase: String?) {
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            val key = vaultKeys[vaultId] ?: loadVaultKey(vaultId)
                ?: throw AppErrorException("err_need_passphrase")
            val enrolled = keyEnvelopeService(client)
                .enrollRecoveryKey(vaultId, key, passphrase)
            noteVaultKeyInfo(vaultId, enrolled.keyVersion, hasRecovery = true)
            update {
                it.copy(
                    pendingRecoveryKey = PendingRecoveryKey(
                        vaultId = vaultId,
                        displayKey = enrolled.recoveryKeyDisplay,
                        enrolled = true,
                        keyVersion = enrolled.keyVersion
                    )
                )
            }
            log("已登记恢复密钥: $vaultId")
        }
    }

    override suspend fun changePassphrase(
        vaultId: String,
        oldPassphrase: String,
        newPassphrase: String,
        recoveryKey: String?
    ) {
        runBusy {
            if (newPassphrase.length < 8) throw AppErrorException("err_passphrase_too_short")
            val client = api ?: throw AppErrorException("err_not_logged_in")
            val rawRecovery = recoveryKey?.takeIf { it.isNotBlank() }
                ?.let { RecoveryKey.decode(it) }
            try {
                val outcome = keyEnvelopeService(client).changePassphrase(
                    vaultId, oldPassphrase, newPassphrase, rawRecovery
                )
                noteVaultKeyInfo(vaultId, outcome.keyVersion, outcome.hasRecoveryEnvelope)
            } finally {
                rawRecovery?.fill(0)
            }
            log("已修改主口令: $vaultId")
        }
    }

    override suspend fun openWithStoredKey(vault: VaultDto) {
        runBusy {
            clearPauseForExplicitOpen()
            val key = loadVaultKey(vault.id) ?: throw AppErrorException("err_need_passphrase")
            E2eeEngine.ensureInitialized()
            openVaultInternal(vault, key)
        }
    }

    private suspend fun storeVaultKey(vaultId: String, key: ByteArray) {
        if (_state.value.requirePassphraseOnStart) return
        val scope = currentAccountScope()
            ?: throw AppErrorException("err_not_logged_in")
        secure.put("vault_key:$scope:$vaultId", Base64Url.encode(key))
        saveUnlockedVaultIds(loadUnlockedVaultIds() + vaultId)
    }

    private suspend fun loadVaultKey(vaultId: String): ByteArray? {
        val scope = currentAccountScope() ?: return null
        val stored = secure.get("vault_key:$scope:$vaultId") ?: return null
        return try {
            Base64Url.decode(stored)
        } catch (_: Exception) {
            null
        }
    }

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
    ) {
        openMutex.withLock {
            openVaultInternalLocked(vault, vaultKey, rootOverride, navigateToSync, preserveNavigation)
        }
        // Opening a space is a reason for the foreground service to be
        // running (it also un-stops a lock/logout paused mirror).
        refreshBackgroundServiceIfEnabled()
    }

    private suspend fun openVaultInternalLocked(
        vault: VaultDto,
        vaultKey: ByteArray,
        rootOverride: String?,
        navigateToSync: Boolean,
        preserveNavigation: Boolean
    ) {
        if (vault.id in _state.value.deletedVaultIds) {
            throw AppErrorException("err_vault_deleted", vault.name)
        }
        // SAF binding (Android): the mirror is the existing root; the
        // bridge is created after the engine starts, below.
        val safUri = secure.get(safUriKey(vault.id))?.takeIf { it.isNotBlank() }
        val root = validateVaultRoot(vault.id, rootOverride ?: mirrorRootPath(vault.id))
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
            throw AppErrorException("err_folder_create_failed", root.path)
        }
        if (!root.canWrite()) {
            throw AppErrorException("err_folder_not_writable", root.path)
        }
        // Bridge first: it writes the mirror, so it must be quiet before
        // the old engine stops and the new one scans.
        stopBridge(vault.id)
        stopEngine(vault.id)
        vaultKeys[vault.id] = vaultKey
        val client = api ?: throw AppErrorException("err_not_logged_in")
        val database = db ?: openSyncDatabase(databasePath).also { db = it }
        // Identity guard for activity callbacks: a stopped engine's
        // late token releases must not clear its successor's count.
        val engineRef = AtomicReference<SyncEngine?>(null)
        val newEngine = SyncEngine(
            vaultId = vault.id,
            vaultName = vault.name,
            rootDir = root,
            deviceId = _state.value.deviceId,
            api = client,
            db = database,
            vaultKey = vaultKey,
            onEvent = { event ->
                // Event list/status update immediately; the expensive
                // full-table file-list reload is coalesced (200 ms) so a
                // burst of sync events does not block the engine thread
                // or recompose the whole tree per file.
                val tagged = ("[" + vault.name + "] " + event).let { if (it.length > 240) it.take(237) + "..." else it }
                val warning = when {
                    event.startsWith("scan_delete_aborted") ->
                        errorKey("err_warn_scan_delete", vault.name)
                    event.startsWith("root_missing") ->
                        errorKey("err_warn_root_missing", vault.name)
                    event.startsWith("root_unreadable") ->
                        errorKey("err_warn_root_unreadable", vault.name)
                    event.startsWith("quota_exceeded") ->
                        errorKey("err_quota_exceeded", vault.name)
                    event.startsWith("rate_limited") ->
                        errorKey(
                            "err_rate_limited",
                            event.substringAfter("retry_after=", "").ifEmpty { vault.name }
                        )
                    else -> null
                }
                update { s ->
                    s.copy(
                        syncStatus = if (s.activeVaultId == vault.id) event else s.syncStatus,
                        syncStatuses = s.syncStatuses + (vault.id to event),
                        events = (listOf(tagged) + s.events).take(50),
                        error = warning ?: s.error,
                        quotaExceeded = when {
                            event.startsWith("quota_exceeded") -> true
                            event.startsWith("uploaded:") -> false
                            else -> s.quotaExceeded
                        },
                        skippedChangesByVault = when {
                            event.startsWith("change_skipped:") ->
                                s.skippedChangesByVault + (vault.id to ((s.skippedChangesByVault[vault.id] ?: 0) + 1))
                            else -> s.skippedChangesByVault
                        }
                    )
                }
                scheduleFileListRefresh(vault.id, database)
            },
            onActivityChanged = { count ->
                if (engines[vault.id] === engineRef.get()) {
                    if (count > 0) {
                        engineActivityCounts[vault.id] = count
                    } else {
                        engineActivityCounts.remove(vault.id)
                    }
                    publishSyncingVaults()
                }
            },
            onSessionRevoked = {
                // Never block the WS/engine thread on the logout network
                // call; run it on the controller scope, once at a time.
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
            onVaultDeleted = { onVaultDeleted(vault.id) }
        )
        engineRef.set(newEngine)
        engines[vault.id] = newEngine
        // With a SAF folder bound, the folder shown to the user is the
        // SAF tree URI; the mirror path stays an implementation detail.
        val displayFolder = safUri ?: root.absolutePath
        update {
            val openVaults = (it.openVaults.filterNot { v -> v.id == vault.id } + vault)
            it.copy(
                phase = if (preserveNavigation) it.phase else AppPhase.SYNC,
                selectedTab = if (navigateToSync && !preserveNavigation) MainTab.SYNC else it.selectedTab,
                selectedVault = if (preserveNavigation) it.selectedVault else vault,
                activeVaultId = if (preserveNavigation) it.activeVaultId else vault.id,
                openVaults = openVaults,
                folderPath = if (!preserveNavigation || it.activeVaultId == vault.id) {
                    displayFolder
                } else {
                    it.folderPath
                },
                folderPaths = it.folderPaths + (vault.id to displayFolder),
                safFolders = if (safUri != null) {
                    it.safFolders + (vault.id to safUri)
                } else {
                    it.safFolders - vault.id
                },
                files = it.files.filterNot { f -> f.vaultId == vault.id },
                syncStatus = if (!preserveNavigation || it.activeVaultId == vault.id) {
                    "preparing"
                } else {
                    it.syncStatus
                },
                syncStatuses = it.syncStatuses + (vault.id to "preparing"),
                error = if (preserveNavigation) it.error else null
            )
        }
        newEngine.start()
        if (safUri != null) {
            // Bridge after engine start: its first reconciliation pass
            // writes the mirror, and the running engine's watcher/scan
            // picks those writes up like any local edit. A bridge that
            // cannot start must not fail the open — the mirror keeps
            // syncing and the warning tells the user SAF is not live.
            try {
                val bridge = createSafBridge(vault.id, safUri, root) { event ->
                    onSafEvent(vault, event)
                }
                if (bridge != null) {
                    bridges[vault.id] = bridge
                    bridgeActivityJobs[vault.id] = actionScope.launch {
                        bridge.isSyncing.collect { syncing ->
                            if (bridges[vault.id] === bridge) {
                                bridgeActivity[vault.id] = syncing
                                publishSyncingVaults()
                            }
                        }
                    }
                    bridge.start()
                } else if (platformName() == "android") {
                    // Null on Android = unparseable URI (desktop has no
                    // SAF and returns null by design).
                    update { it.copy(error = errorKey("err_warn_saf_unavailable", vault.name)) }
                    log("SAF 目录不可用，镜像继续同步: ${vault.name}")
                }
            } catch (e: Exception) {
                bridges.remove(vault.id)
                clearBridgeActivity(vault.id)
                update { it.copy(error = errorKey("err_warn_saf", vault.name)) }
                log("SAF 桥启动失败，镜像继续同步: ${vault.name} ${e::class.simpleName}")
            }
        }
        if (_state.value.syncPaused) {
            // A pause landed while this open was in flight (explicit
            // opens clear the pause first, so this is the race): honor
            // it — space stays open with its key, engine/bridge stop.
            stopBridge(vault.id)
            stopEngine(vault.id)
            update { s ->
                s.copy(syncStatuses = s.syncStatuses + (vault.id to "paused"))
            }
        }
        val states = database.syncDao().stateSummariesForVault(vault.id)
        update { s ->
            s.copy(files = s.files.filterNot { f -> f.vaultId == vault.id } +
                states.map { it.toEntry() }.sortedBy { it.path })
        }
        log("已开始同步: ${vault.name}")
    }

    /**
     * Coalesces file-list reloads per vault: at most one pending refresh,
     * fired 200 ms after the first event of a burst. Events arriving while
     * the query runs schedule one more pass, so the list still converges.
     */
    private fun scheduleFileListRefresh(vaultId: String, database: SyncDatabase) {
        if (closed.get()) return
        lateinit var job: Job
        job = actionScope.launch {
            delay(FILE_REFRESH_COALESCE_MS)
            fileRefreshJobs.remove(vaultId, job)
            try {
                val states = withContext(Dispatchers.IO) {
                    database.syncDao().stateSummariesForVault(vaultId)
                }
                update { st ->
                    st.copy(
                        files = st.files.filterNot { it.vaultId == vaultId } +
                            states.map { it.toEntry() }.sortedBy { it.path }
                    )
                }
            } catch (_: CancellationException) {
            } catch (_: Exception) {
            }
        }
        val existing = fileRefreshJobs.putIfAbsent(vaultId, job)
        if (existing != null && existing.isActive) {
            job.cancel()
        } else if (existing != null) {
            fileRefreshJobs[vaultId] = job
        }
    }

    private fun com.rsync.shared.db.LocalSyncStateSummary.toEntry() = SyncFileEntry(
        fileId = fileId,
        vaultId = vaultId,
        path = path,
        revision = revision,
        deleted = isDeleted,
        sizeBytes = localSizeBytes,
        updatedAt = updatedAt
    )


    private fun canonicalPath(file: File): String {
        val path = try {
            file.canonicalFile.path
        } catch (_: Exception) {
            file.absoluteFile.normalize().path
        }
        // Windows paths are case-insensitive; compare folded there.
        return if (platformName() == "windows") path.lowercase() else path
    }

    private fun isSameOrInside(path: String, ancestor: String): Boolean =
        path == ancestor || path.startsWith(ancestor.trimEnd('/', '\\') + File.separator)

    private fun overlaps(a: String, b: String): Boolean =
        isSameOrInside(a, b) || isSameOrInside(b, a)

    /**
     * Validates a candidate sync root and returns its canonical [File].
     * Rejects: blank/relative paths, existing non-directories, filesystem /
     * home / system roots (and anything inside a system tree outside the
     * user's home), the app's own data dir (~/.rsync), and any overlap or
     * nesting with another vault's root (saved, in state, or its default).
     * The vault's own current root is allowed (re-opening in place).
     */
    private suspend fun validateVaultRoot(vaultId: String, rawPath: String): File {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) throw AppErrorException("err_folder_empty")
        val candidate = File(trimmed)
        if (!candidate.isAbsolute) throw AppErrorException("err_folder_not_absolute", trimmed)
        if (candidate.exists() && !candidate.isDirectory) {
            throw AppErrorException("err_folder_not_directory", trimmed)
        }
        val root = File(canonicalPath(candidate))
        val path = canonicalPath(root)
        val home = File(System.getProperty("user.home") ?: ".")
        val homePath = canonicalPath(home)
        val appDataPath = canonicalPath(File(home, ".rsync"))
        val parent = root.parentFile
        if (parent == null || path == homePath || overlaps(path, appDataPath)) {
            throw AppErrorException("err_folder_unsafe", root.path)
        }
        // Ancestors of home (/home, /Users, C:\\Users) would swallow every
        // account on the machine; the home dir itself is rejected above.
        if (isSameOrInside(homePath, path)) {
            throw AppErrorException("err_folder_unsafe", root.path)
        }
        if (!isSameOrInside(path, homePath)) {
            val systemRoots = listOf(
                "/etc", "/usr", "/bin", "/sbin", "/var", "/boot", "/dev",
                "/proc", "/sys", "/System", "/Library", "/private", "/opt",
                "/data", "/system",
                "c:\\windows", "c:\\program files", "c:\\program files (x86)",
                "c:\\programdata", "c:\\users"
            )
            // Shared-storage roots themselves are unsafe, but a folder
            // inside them (e.g. /storage/emulated/0/rsync) is a normal
            // user choice on Android, so these are exact matches only.
            val exactRoots = setOf("/storage/emulated/0", "/sdcard")
            if (path in exactRoots || systemRoots.any { overlaps(path, it) }) {
                throw AppErrorException("err_folder_unsafe", root.path)
            }
        }
        // Overlap / nesting against every other vault's root: the one in
        // state, the persisted one, and its default (a not-yet-opened vault
        // will land on the default, so nesting under it is still a clash).
        for (other in _state.value.vaults) {
            if (other.id == vaultId) continue
            val known = listOfNotNull(
                // folderPaths shows the SAF tree URI when one is bound;
                // that is not a filesystem path and must not take part
                // in overlap checks (the mirror root below still does).
                _state.value.folderPaths[other.id]?.takeUnless { it.contains("://") },
                secure.get("vault_root_${other.id}"),
                File(home, "RsyncVaults/${other.id}").absolutePath
            )
            if (known.any { overlaps(path, canonicalPath(File(it))) }) {
                throw AppErrorException("err_folder_overlaps_vault", other.name)
            }
        }
        return root
    }

    override suspend fun changeFolder(vaultId: String, newPath: String) {
        runBusy {
            clearPauseForExplicitOpen()
            val vault = _state.value.vaults.firstOrNull { it.id == vaultId }
                ?: throw AppErrorException("err_vault_not_found")
            // A vault unlocked earlier (key stored locally) can change its
            // root without being open; without any key this is an error the
            // user must see, not a silent no-op.
            val key = vaultKeys[vaultId] ?: loadVaultKey(vaultId)
                ?: throw AppErrorException("err_need_passphrase")
            val root = validateVaultRoot(vaultId, newPath)
            // Open on the new root first (staying on the current tab); only
            // persist it once the engine actually started there, so a
            // failed change never strands the vault on a bad path.
            openVaultInternal(vault, key, rootOverride = root.path, navigateToSync = false)
            secure.put("vault_root_" + vaultId, root.path)
            // With SAF bound this moved the mirror; the displayed folder
            // stays the SAF tree URI.
            update {
                it.copy(
                    folderPaths = it.folderPaths +
                        (vaultId to (it.safFolders[vaultId] ?: root.path))
                )
            }
        }
    }

    override fun stopVault(vaultId: String) {
        stopBridge(vaultId)
        val wasOpen = stopEngine(vaultId) ||
            _state.value.openVaults.any { it.id == vaultId }
        vaultKeys.remove(vaultId)?.fill(0)
        fileRefreshJobs.remove(vaultId)?.cancel()
        if (!wasOpen) {
            update { it.copy(error = errorKey("err_vault_not_open")) }
            return
        }
        update { s ->
            val open = s.openVaults.filterNot { it.id == vaultId }
            val nextActive = if (s.activeVaultId != vaultId) s.activeVaultId
                             else open.firstOrNull()?.id
            val nextVault = nextActive?.let { id -> open.firstOrNull { it.id == id } }
            s.copy(
                openVaults = open,
                activeVaultId = nextActive,
                selectedVault = nextVault,
                // Drop the stopped vault's transient state; folderPaths is
                // kept on purpose (its root is still its root).
                files = s.files.filterNot { it.vaultId == vaultId },
                skippedChangesByVault = s.skippedChangesByVault - vaultId,
                syncStatuses = s.syncStatuses - vaultId,
                folderPath = nextActive?.let { id -> s.folderPaths[id] } ?: "",
                syncStatus = nextActive?.let { id -> s.syncStatuses[id] } ?: "",
                phase = if (open.isEmpty()) AppPhase.VAULTS else s.phase,
                selectedTab = if (open.isEmpty()) MainTab.SPACES else s.selectedTab
            )
        }
        log("已停止同步: " + vaultId)
    }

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

    /**
     * `history/purge` is step-up gated: the access token must have been
     * issued within the last 600 s, otherwise the server answers
     * `403 step_up_required` before doing any work. Per protocol the
     * client refreshes once and retries; the purge itself was not
     * executed, so replaying it after refresh is safe. A second refusal
     * (or a failed refresh) surfaces as [AppErrorException]
     * `err_step_up_required` so the UI can guide an explicit retry
     * instead of a generic auth failure.
     */
    private suspend fun purgeWithStepUpRetry(
        client: ApiClient,
        vaultId: String,
        request: PurgeRequest
    ): PurgeResponse {
        try {
            return client.purge(vaultId, request)
        } catch (e: ApiException) {
            if (e.code != "step_up_required") throw e
        }
        try {
            client.forceRefresh()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw AppErrorException("err_step_up_required")
        }
        return try {
            client.purge(vaultId, request)
        } catch (e: ApiException) {
            if (e.code == "step_up_required") {
                throw AppErrorException("err_step_up_required")
            }
            throw e
        }
    }

    override suspend fun purgeHistory(vault: VaultDto, mode: String, days: Int?, keepCount: Int?, dryRun: Boolean) {
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            if (vault.id in _state.value.deletedVaultIds) {
                throw AppErrorException("err_vault_deleted", vault.name)
            }
            val resp = try {
                purgeWithStepUpRetry(
                    client,
                    vault.id,
                    PurgeRequest(mode = mode, days = days, keepCount = keepCount, dryRun = dryRun)
                )
            } catch (e: ApiException) {
                if (e.code == "step_up_required") {
                    update { it.copy(stepUpRequired = true) }
                }
                throw e
            }
            update { it.copy(stepUpRequired = false) }
            log(
                if (dryRun) "预估清理 ${resp.deletedVersions} 个版本，可释放 ${resp.reclaimableBytes} 字节"
                else "已安排清理 ${resp.deletedVersions} 个版本，预计释放 ${resp.reclaimableBytes} 字节"
            )
            if (!dryRun) refreshVaultsInternal(client)
        }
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
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            val current = _state.value
            val cursor = if (append && current.trashVaultId == vaultId) {
                current.trashItems.lastOrNull()
            } else {
                null
            }
            val page = client.deleted(
                vaultId = vaultId,
                beforeDeletedAt = cursor?.deletedAt,
                beforeFileId = cursor?.fileId,
                limit = TRASH_PAGE_SIZE
            )
            val entries = withVaultPathKeys(vaultId) { pathKey, _ ->
                page.items.map { item ->
                    TrashEntry(
                        fileId = item.fileId,
                        // One undecryptable entry must not hide the rest
                        // of the bin; the UI shows a placeholder and
                        // rename-restore remains available.
                        path = try {
                            E2eeEngine.decryptPath(pathKey, vaultId, item.fileId, item.encryptedPath)
                        } catch (_: Exception) {
                            null
                        },
                        lastContentVersionId = item.lastContentVersionId,
                        currentRevision = item.currentRevision,
                        ciphertextBytes = item.ciphertextBytes,
                        deletedAt = item.deletedAt
                    )
                }
            }
            update { state ->
                val base = if (append && state.trashVaultId == vaultId) {
                    state.trashItems
                } else {
                    emptyList()
                }
                // Dedupe by fileId: a restore/purge racing the page fetch
                // (or a repeated append) must not show an entry twice.
                val merged = (base + entries).distinctBy { it.fileId }
                state.copy(
                    trashVaultId = vaultId,
                    trashItems = merged,
                    trashHasMore = page.hasMore,
                    trashConflictFileId = state.trashConflictFileId
                        ?.takeIf { id -> merged.any { it.fileId == id } }
                )
            }
        }
    }

    override suspend fun restoreTrashItem(vaultId: String, fileId: String, newPath: String?) {
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            val entry = _state.value.trashItems.firstOrNull {
                it.fileId == fileId && _state.value.trashVaultId == vaultId
            } ?: throw AppErrorException("err_trash_item_gone")
            val renameTo = newPath?.trim()?.takeIf { it.isNotEmpty() && it != entry.path }
            // Override path/hash must be provided as a pair (protocol
            // 5.3); both are derived locally under the vault key.
            val override = renameTo?.let { target ->
                try {
                    withVaultPathKeys(vaultId) { pathKey, pathMacKey ->
                        val normalized = E2eeEngine.normalizePath(target)
                        E2eeEngine.encryptPath(pathKey, vaultId, fileId, normalized) to
                            E2eeEngine.pathHash(pathMacKey, normalized)
                    }
                } catch (e: CryptoException) {
                    throw AppErrorException("err_restore_path_invalid")
                }
            }
            try {
                client.restore(
                    vaultId,
                    fileId,
                    RestoreRequest(
                        targetVersionId = entry.lastContentVersionId,
                        expectedRevision = entry.currentRevision,
                        overrideEncryptedPath = override?.first,
                        overridePathHash = override?.second,
                        deviceId = _state.value.deviceId
                    )
                )
            } catch (e: ApiException) {
                if (e.code == "path_conflict") {
                    // An active file occupies the target path: flag the
                    // entry so the UI opens rename-restore for it.
                    update { it.copy(trashConflictFileId = fileId) }
                    throw AppErrorException("err_restore_path_conflict")
                }
                throw e
            }
            update { state ->
                state.copy(
                    trashItems = state.trashItems.filterNot { it.fileId == fileId },
                    trashConflictFileId = state.trashConflictFileId
                        ?.takeIf { it != fileId }
                )
            }
            log("已从回收站恢复: ${renameTo ?: entry.path ?: fileId}")
            // The server broadcasts cursor_advanced excluding the
            // originating device, so our own restore never triggers a
            // WS pull; without pulling explicitly here the file would
            // only reappear at the periodic fallback (up to 5 minutes
            // while WS is healthy). Pull now, then kick the SAF bridge
            // so the restored file is exported to the user's folder
            // immediately instead of at its next periodic round.
            engines[vaultId]?.pullNow()
            bridges[vaultId]?.syncNow()
            refreshVaultsInternal(client)
        }
    }

    override suspend fun emptyTrash(vaultId: String) {
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            val resp = try {
                purgeWithStepUpRetry(
                    client,
                    vaultId,
                    PurgeRequest(mode = "deleted_only", dryRun = false)
                )
            } catch (e: AppErrorException) {
                if (e.key == "err_step_up_required") {
                    // Keep an explicit retry entry in the UI; the bin was
                    // not emptied.
                    update { it.copy(trashStepUpRetryVaultId = vaultId) }
                }
                throw e
            }
            update { state ->
                state.copy(
                    trashItems = if (state.trashVaultId == vaultId) {
                        emptyList()
                    } else {
                        state.trashItems
                    },
                    trashHasMore = if (state.trashVaultId == vaultId) {
                        false
                    } else {
                        state.trashHasMore
                    },
                    trashConflictFileId = null,
                    trashStepUpRetryVaultId = state.trashStepUpRetryVaultId
                        ?.takeIf { it != vaultId }
                )
            }
            log("已清空回收站，安排清理 ${resp.deletedVersions} 个版本，预计释放 ${resp.reclaimableBytes} 字节")
            refreshVaultsInternal(client)
        }
    }

    override suspend fun updatePolicy(vault: VaultDto, retentionDays: Int, maxVersions: Int) {
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            client.patchVault(
                vault.id,
                PatchVaultRequest(retentionDays = retentionDays, maxVersions = maxVersions)
            )
            refreshVaultsInternal(client)
            log("已更新保留策略 ${vault.name}: ${retentionDays}天 / ${maxVersions}版本")
        }
    }

    override suspend fun deleteVault(vault: VaultDto) {
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            // DELETE /vaults/:id is step-up gated like history/purge
            // (token age <= 600 s). ApiClient pre-refreshes and retries
            // once on 403 step_up_required, so a refusal reaching here
            // means refresh could not help: flag it for re-login
            // guidance and surface err_step_up_required. The vault was
            // NOT deleted server-side, so nothing local may be torn
            // down — engine, key and state all stay exactly as they
            // were, and the user can retry after signing in again.
            // Converting to AppErrorException (as purgeWithStepUpRetry
            // does) also keeps runBusy from mapping the ApiException a
            // second time via apiErrorKey.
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
            fileRefreshJobs.remove(vault.id)?.cancel()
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
        if (silent && System.currentTimeMillis() - lastSessionsRefreshAtMs < SILENT_REFRESH_DEBOUNCE_MS) return
        runBusy(silent = silent) {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            val sessions = client.listSessions()
            lastSessionsRefreshAtMs = System.currentTimeMillis()
            update { it.copy(sessions = sessions) }
        }
    }

    override suspend fun revokeSession(sessionId: String) {
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            client.revokeSession(sessionId)
            update { it.copy(sessions = it.sessions.filterNot { s -> s.id == sessionId }) }
            log("已吊销设备会话 $sessionId")
        }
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
        fileRefreshJobs.values.forEach { it.cancel() }
        fileRefreshJobs.clear()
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
            fileRefreshJobs.values.forEach { it.cancel() }
            fileRefreshJobs.clear()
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
        runBusy {
            val client = api ?: throw AppErrorException("err_not_logged_in")
            client.patchVault(vault.id, PatchVaultRequest(name = name))
            refreshVaultsInternal(client)
            log("已重命名空间: " + vault.name + " -> " + name)
            // Restart the engine so events and the open list use the new name.
            if (engines.containsKey(vault.id)) {
                val key = vaultKeys[vault.id] ?: loadVaultKey(vault.id)
                    ?: throw AppErrorException("err_need_passphrase")
                val updated = _state.value.vaults.firstOrNull { it.id == vault.id }
                    ?: throw AppErrorException("err_vault_not_found")
                openVaultInternal(updated, key, navigateToSync = false)
            }
        }
    }

    override suspend fun setSafFolder(vaultId: String, treeUri: String?) {
        runBusy {
            val vault = _state.value.vaults.firstOrNull { it.id == vaultId }
                ?: _state.value.openVaults.firstOrNull { it.id == vaultId }
                ?: throw AppErrorException("err_vault_not_found")
            val uri = treeUri?.trim()?.takeIf { it.isNotEmpty() }
            val isOpen = _state.value.openVaults.any { it.id == vaultId }
            // Resolve the restart key before persisting anything, so a
            // failure cannot leave a stored binding the running bridge
            // does not reflect.
            val restartKey = if (isOpen && !_state.value.syncPaused) {
                vaultKeys[vaultId] ?: loadVaultKey(vaultId)
                    ?: throw AppErrorException("err_need_passphrase")
            } else {
                null
            }
            if (uri != null) secure.put(safUriKey(vaultId), uri) else secure.remove(safUriKey(vaultId))
            val displayFolder = uri ?: mirrorRootPath(vaultId)
            update { s ->
                s.copy(
                    safFolders = if (uri != null) {
                        s.safFolders + (vaultId to uri)
                    } else {
                        s.safFolders - vaultId
                    },
                    folderPaths = s.folderPaths + (vaultId to displayFolder),
                    folderPath = if (s.activeVaultId == vaultId) displayFolder else s.folderPath
                )
            }
            // Open (and not paused): restart in place so the bridge
            // binds/unbinds now. Closed or paused: the stored setting
            // applies at the next open/resume. Unbinding deletes
            // nothing — files stay in the mirror and in the SAF folder.
            if (restartKey != null) {
                openVaultInternal(
                    vault, restartKey,
                    navigateToSync = false, preserveNavigation = true
                )
            }
            log(
                if (uri != null) "已绑定 SAF 目录: ${vault.name}"
                else "已解除 SAF 目录（文件保留在镜像与 SAF 目录中）: ${vault.name}"
            )
        }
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
        val engine = engines[vaultId] ?: return
        runBusy {
            val ok = withContext(Dispatchers.IO) { engine.forceFullResync() }
            if (ok) {
                update { s ->
                    s.copy(skippedChangesByVault = s.skippedChangesByVault - vaultId)
                }
                bridges[vaultId]?.syncNow()
                db?.let { scheduleFileListRefresh(vaultId, it) }
                api?.let { refreshVaultsInternal(it) }
                log("已完成全量快照校准")
            } else {
                log("全量快照校准未完成，请稍后重试")
            }
        }
    }

    override fun syncNow() {
        if (_state.value.syncPaused) {
            log("同步已暂停，未执行立即同步")
            return
        }
        engines.values.forEach { runCatching { it.syncNow() } }
        bridges.values.forEach { runCatching { it.syncNow() } }
        if (engines.isEmpty() && _state.value.backgroundSyncEnabled) {
            // Service "sync now" with nothing open yet (e.g. the boot
            // ensure failed offline): open unlocked spaces first.
            actionScope.launch { ensureBackgroundSync() }
        }
        log("已触发立即同步")
    }

    override fun setSyncPaused(paused: Boolean) {
        if (_state.value.syncPaused == paused) {
            // Idempotent, but still re-mirror: the FGS prefs must never
            // disagree with the controller after a repeated call.
            notifyBackgroundSettings()
            return
        }
        update { it.copy(syncPaused = paused) }
        notifyBackgroundSettings()
        if (paused) {
            // Stop engines/bridges but keep openVaults + vaultKeys, so
            // resume needs no passphrase and loses no place.
            stopAllBridges()
            stopAllEngines()
            update { s ->
                s.copy(
                    syncStatuses = s.openVaults.associate { it.id to "paused" },
                    syncStatus = if (s.activeVaultId != null) "paused" else s.syncStatus
                )
            }
            log("同步已暂停")
        } else {
            log("同步已继续")
            actionScope.launch { resumePausedVaults() }
        }
    }

    /** Reopens every still-open space after a pause, in place. */
    private suspend fun resumePausedVaults() {
        for (vault in _state.value.openVaults) {
            if (_state.value.syncPaused || closed.get()) return
            if (engines.containsKey(vault.id)) continue
            val key = vaultKeys[vault.id] ?: loadVaultKey(vault.id)
            if (key == null) {
                log("恢复同步需要主口令: ${vault.name}")
                continue
            }
            try {
                openVaultInternal(
                    vault, key,
                    navigateToSync = false, preserveNavigation = true
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("恢复同步失败: ${vault.name} ${e::class.simpleName}")
            }
        }
        refreshBackgroundServiceIfEnabled()
    }

    override suspend fun ensureBackgroundSync() {
        if (closed.get()) return
        if (!initializedOnce.get()) {
            initialize()
            // initialize() returns at once when another caller is
            // already running it; wait (bounded) for that run to land
            // before judging what can be opened.
            var waitedMs = 0
            while (!initializedOnce.get() && waitedMs < ENSURE_INIT_WAIT_MS) {
                delay(100)
                waitedMs += 100
            }
        } else if (_state.value.offline && _state.value.backgroundSyncEnabled) {
            // Stored session, server was unreachable at init: a periodic
            // service ensure is the retry that recovers once the network
            // is back (initialize is the offline-retry path).
            initialize()
        }
        val state = _state.value
        if (!state.backgroundSyncEnabled || state.syncPaused) return
        if (!ensureMutex.tryLock()) return
        try {
            for (vaultId in _state.value.unlockedVaultIds) {
                if (_state.value.syncPaused || closed.get()) break
                if (vaultId in _state.value.deletedVaultIds) continue
                if (engines.containsKey(vaultId)) continue
                if (_state.value.openVaults.any { it.id == vaultId }) continue
                val vault = _state.value.vaults.firstOrNull { it.id == vaultId }
                    ?: continue
                // Stored key required: with require-passphrase-on-start
                // (or after lock) there is none and the space simply
                // stays closed until the user unlocks it.
                val key = loadVaultKey(vaultId) ?: continue
                try {
                    openVaultInternal(
                        vault, key,
                        navigateToSync = false, preserveNavigation = true
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("后台打开空间失败: ${vault.name} ${e::class.simpleName}")
                }
            }
        } finally {
            ensureMutex.unlock()
        }
    }

    /** Maps an API failure to a localization key by status/code family. */
    private fun apiErrorKey(e: ApiException): String = when {
        e.code == "step_up_required" -> "err_step_up_required"
        e.code == "vault_deleted" -> "err_vault_deleted"
        e.code == "quota_exceeded" || e.status == 413 -> "err_quota_exceeded"
        e.code == "session_revoked" -> "err_session_expired"
        e.code == "email_not_verified" -> "err_email_not_verified"
        e.code == "registration_closed" -> "err_registration_closed"
        e.code == "path_conflict" -> "err_restore_path_conflict"
        e.code.contains("turnstile", ignoreCase = true) ||
            e.code.contains("captcha", ignoreCase = true) -> "err_turnstile_failed"
        e.status == 401 || e.status == 403 -> "err_auth_failed"
        e.status == 404 -> "err_not_found"
        e.status == 409 -> "err_conflict"
        e.status == 429 -> "err_rate_limited"
        e.status >= 500 -> "err_server"
        e.code == "network_timeout" -> "err_network_timeout"
        e.status == 0 -> "err_network"
        e.status == 400 || e.status == 422 -> "err_bad_request"
        else -> "err_api"
    }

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
                if (!silent) update { it.copy(error = errorKey(e.key, e.arg)) }
            } catch (e: ApiException) {
                if (!silent) {
                    val arg = when {
                        e.code == "rate_limited" || e.status == 429 ->
                            e.details?.retryAfterSeconds?.toString() ?: e.code
                        e.code == "quota_exceeded" ->
                            listOfNotNull(e.details?.usedBytes, e.details?.quotaBytes)
                                .joinToString("/").ifEmpty { e.code }
                        else -> e.code
                    }
                    update {
                        it.copy(
                            error = errorKey(apiErrorKey(e), arg),
                            quotaExceeded = it.quotaExceeded || e.code == "quota_exceeded"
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

    /**
     * Extracts the `sub` (user id) claim from an access JWT without
     * verifying the signature. Only a fallback for sessions stored before
     * user_id was persisted; the value is used solely as AAD binding input
     * (a wrong value fails AEAD verification, it cannot grant access —
     * the server authenticates the token itself on every request).
     */
    private fun jwtSubject(accessToken: String?): String? {
        val payload = accessToken?.split('.')?.getOrNull(1) ?: return null
        val json = try {
            java.util.Base64.getUrlDecoder().decode(payload).decodeToString()
        } catch (_: Exception) {
            return null
        }
        return Regex("\"sub\"\\s*:\\s*\"([A-Za-z0-9_-]+)\"")
            .find(json)?.groupValues?.getOrNull(1)
    }

    private companion object {
        const val FILE_REFRESH_COALESCE_MS = 200L
        const val TRASH_PAGE_SIZE = 50
        const val SILENT_REFRESH_DEBOUNCE_MS = 5_000L
        const val ENSURE_INIT_WAIT_MS = 30_000
    }
}
