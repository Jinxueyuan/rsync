package com.rsync.shared.app

import com.rsync.shared.crypto.Base64Url
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.SyncDatabase
import com.rsync.shared.db.defaultDatabaseFilePath
import com.rsync.shared.db.openSyncDatabase
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.network.ServerUrlException
import com.rsync.shared.network.StoredTokens
import com.rsync.shared.network.serverOriginOrNull
import com.rsync.shared.network.validateServerBaseUrl
import com.rsync.shared.protocol.PatchVaultRequest
import com.rsync.shared.protocol.PurgeRequest
import com.rsync.shared.protocol.SessionDto
import com.rsync.shared.protocol.VaultDto
import com.rsync.shared.protocol.newDeviceId
import com.rsync.shared.sync.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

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
    private val engines = java.util.concurrent.ConcurrentHashMap<String, SyncEngine>()
    private val vaultKeys = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    private fun update(block: (AppState) -> AppState) {
        _state.value = block(_state.value)
    }

    private fun log(message: String) {
        update { it.copy(audit = (listOf(message) + it.audit).take(50)) }
    }

    override suspend fun initialize() {
        withContext(Dispatchers.IO) {
            try {
                E2eeEngine.ensureInitialized()
                db = openSyncDatabase(databasePath)
                val storedBaseUrl = secure.get("base_url")
                val rawBaseUrl = storedBaseUrl ?: "http://127.0.0.1:8787"
                val deviceId = secure.get("device_id") ?: newDeviceId().also {
                    secure.put("device_id", it)
                }
                val language = secure.get("language") ?: "zh"
                // A stored address that is no longer acceptable (e.g. a
                // remote http:// saved by an older build) must not receive
                // the stored tokens: purge them and let the user fix the
                // address on the auth screen instead of silently using it.
                val validated = try {
                    validateServerBaseUrl(rawBaseUrl)
                } catch (e: ServerUrlException) {
                    clearTokensSync()
                    api = null
                    update {
                        it.copy(
                            phase = AppPhase.AUTH,
                            baseUrl = rawBaseUrl,
                            deviceId = deviceId,
                            language = language,
                            unlockedVaultIds = loadUnlockedVaultIds(),
                            error = e.message
                        )
                    }
                    return@withContext
                }
                val baseUrl = validated.normalizedUrl
                val access = secure.get("access_token")
                val refresh = secure.get("refresh_token")
                val sessionId = secure.get("session_id")
                val client = ApiClient(baseUrl)
                client.onTokensChanged = { t -> kotlinx.coroutines.runBlocking { persistTokens(t) } }
                var authError: String? = null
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
                        // without ever sending them to this origin.
                        clearTokensSync()
                        authError = "服务器地址已变更，已清除旧服务器的登录状态，请重新登录"
                    } else {
                        client.loadTokens(StoredTokens(access, refresh, sessionId, validated.origin))
                        api = client
                        try {
                            val dash = client.dashboard()
                            val unlocked = loadUnlockedVaultIds()
                            update {
                                it.copy(
                                    phase = AppPhase.VAULTS,
                                    baseUrl = baseUrl,
                                    deviceId = deviceId,
                                    email = secureGetSync("email") ?: "",
                                    language = language,
                                    vaults = dash.vaults,
                                    totalUsedBytes = dash.totalUsedBytes,
                                    quotaBytes = dash.quotaBytes,
                                    unlockedVaultIds = unlocked
                                )
                            }
                            return@withContext
                        } catch (_: Exception) {
                            client.clearTokens()
                            clearTokensSync()
                        }
                    }
                } else if (access != null || refresh != null || sessionId != null) {
                    // Incomplete token set cannot be used; do not keep it.
                    clearTokensSync()
                }
                api = client
                update {
                    it.copy(
                        phase = AppPhase.AUTH,
                        baseUrl = baseUrl,
                        deviceId = deviceId,
                        language = language,
                        unlockedVaultIds = loadUnlockedVaultIds(),
                        error = authError
                    )
                }
            } catch (e: Exception) {
                update { it.copy(phase = AppPhase.AUTH, error = e.message ?: "初始化失败") }
            }
        }
    }

    private fun secureGetSync(key: String): String? = kotlinx.coroutines.runBlocking { secure.get(key) }

    private fun loadUnlockedVaultIds(): Set<String> {
        val raw = secureGetSync("vault_ids") ?: return emptySet()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    private suspend fun saveUnlockedVaultIds(ids: Set<String>) {
        secure.put("vault_ids", ids.joinToString(","))
        update { it.copy(unlockedVaultIds = ids) }
    }

    private suspend fun persistTokens(t: StoredTokens) {
        if (t.accessToken != null) secure.put("access_token", t.accessToken) else secure.remove("access_token")
        if (t.refreshToken != null) secure.put("refresh_token", t.refreshToken) else secure.remove("refresh_token")
        if (t.sessionId != null) secure.put("session_id", t.sessionId) else secure.remove("session_id")
        // Record which origin issued the tokens alongside them.
        if (t.origin != null) secure.put("token_origin", t.origin) else secure.remove("token_origin")
    }

    private suspend fun clearTokensSync() {
        secure.remove("access_token")
        secure.remove("refresh_token")
        secure.remove("session_id")
        secure.remove("token_origin")
    }

    override fun setBaseUrl(url: String) {
        // Keep the raw text while typing (normalizing here would eat the
        // slashes of "https://"); it is validated on login/register and
        // inline in the auth UI.
        update { it.copy(baseUrl = url) }
    }

    /**
     * Returns a client for the address currently in state, validating it
     * first (invalid or remote-http addresses throw and surface as an error
     * instead of being used silently). Switching to a different base URL
     * clears the old server's tokens before any request is made. The new
     * address itself is only persisted after a successful login/register.
     */
    private suspend fun ensureClient(): ApiClient {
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
            clearTokensSync()
        }
        current?.close()
        val client = ApiClient(validated.normalizedUrl)
        client.onTokensChanged = { t -> kotlinx.coroutines.runBlocking { persistTokens(t) } }
        api = client
        return client
    }

    override suspend fun login(email: String, password: String, turnstileToken: String, deviceName: String) {
        runBusy {
            val client = ensureClient()
            val resp = client.login(
                email = email.trim(),
                password = password,
                turnstileToken = turnstileToken.ifBlank { "dev-bypass" },
                deviceId = _state.value.deviceId,
                deviceName = deviceName.ifBlank { "rsync desktop" }
            )
            // Only persist the (possibly new) server address once login has
            // actually succeeded against it.
            secure.put("base_url", client.baseUrl)
            secure.put("email", resp.user.email)
            update { it.copy(email = resp.user.email) }
            refreshVaultsInternal(client)
            update { it.copy(phase = AppPhase.VAULTS) }
        }
    }

    override suspend fun register(email: String, password: String, turnstileToken: String, deviceName: String) {
        runBusy {
            val client = ensureClient()
            val resp = client.register(
                email = email.trim(),
                password = password,
                turnstileToken = turnstileToken.ifBlank { "dev-bypass" },
                deviceId = _state.value.deviceId,
                deviceName = deviceName.ifBlank { "rsync desktop" }
            )
            // Only persist the (possibly new) server address once
            // registration has actually succeeded against it.
            secure.put("base_url", client.baseUrl)
            secure.put("email", resp.user.email)
            update { it.copy(email = resp.user.email) }
            refreshVaultsInternal(client)
            update { it.copy(phase = AppPhase.VAULTS) }
        }
    }

    override suspend fun refreshVaults() {
        val client = api ?: return
        runBusy { refreshVaultsInternal(client) }
    }

    private suspend fun refreshVaultsInternal(client: ApiClient) {
        val dash = client.dashboard()
        update {
            it.copy(
                vaults = dash.vaults,
                totalUsedBytes = dash.totalUsedBytes,
                quotaBytes = dash.quotaBytes,
                unlockedVaultIds = loadUnlockedVaultIds()
            )
        }
    }

    override suspend fun createVault(name: String, passphrase: String) {
        runBusy {
            if (passphrase.length < 8) throw IllegalArgumentException("主口令至少 8 位")
            val client = api ?: throw IllegalStateException("未登录")
            E2eeEngine.ensureInitialized()
            val vaultKey = E2eeEngine.generateVaultKey()
            val envelope = E2eeEngine.createKeyEnvelope(passphrase, vaultKey)
            val vault = client.createVault(
                com.rsync.shared.protocol.CreateVaultRequest(
                    name = name.trim().ifEmpty { "我的 Vault" },
                    keyEnvelope = envelope
                )
            )
            storeVaultKey(vault.id, vaultKey)
            refreshVaultsInternal(client)
            log("已创建 Vault: ${vault.name}")
        }
    }

    override suspend fun unlockAndOpen(vault: VaultDto, passphrase: String) {
        runBusy {
            val client = api ?: throw IllegalStateException("未登录")
            E2eeEngine.ensureInitialized()
            val envelope = client.getKeyEnvelope(vault.id).keyEnvelope
            val vaultKey = E2eeEngine.unlockVaultKey(passphrase, envelope)
            storeVaultKey(vault.id, vaultKey)
            openVaultInternal(vault, vaultKey)
        }
    }

    override suspend fun openWithStoredKey(vault: VaultDto) {
        runBusy {
            val key = loadVaultKey(vault.id) ?: throw IllegalStateException("需要输入主口令解锁")
            E2eeEngine.ensureInitialized()
            openVaultInternal(vault, key)
        }
    }

    private suspend fun storeVaultKey(vaultId: String, key: ByteArray) {
        secure.put("vault_key_$vaultId", Base64Url.encode(key))
        saveUnlockedVaultIds(loadUnlockedVaultIds() + vaultId)
    }

    private suspend fun loadVaultKey(vaultId: String): ByteArray? {
        val stored = secure.get("vault_key_$vaultId") ?: return null
        return try {
            Base64Url.decode(stored)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun openVaultInternal(vault: VaultDto, vaultKey: ByteArray) {
        engines.remove(vault.id)?.stop()
        vaultKeys[vault.id] = vaultKey
        val home = System.getProperty("user.home") ?: "."
        val savedRoot = secure.get("vault_root_${vault.id}")
        val defaultRoot = File(home, "RsyncVaults/${vault.id}").absolutePath
        val rootPath = savedRoot ?: defaultRoot
        val root = File(rootPath).apply { mkdirs() }
        val client = api ?: throw IllegalStateException("未登录")
        val database = db ?: openSyncDatabase(databasePath).also { db = it }
        val newEngine = SyncEngine(
            vaultId = vault.id,
            vaultName = vault.name,
            rootDir = root,
            deviceId = _state.value.deviceId,
            api = client,
            db = database,
            vaultKey = vaultKey,
            onEvent = { event ->
                val tagged = "[" + vault.name + "] " + event
                update { s ->
                    s.copy(
                        syncStatus = if (s.activeVaultId == vault.id) event else s.syncStatus,
                        syncStatuses = s.syncStatuses + (vault.id to event),
                        events = (listOf(tagged) + s.events).take(50)
                    )
                }
                kotlinx.coroutines.runBlocking {
                    try {
                        val states = database.syncDao().statesForVault(vault.id)
                        update { st ->
                            st.copy(files = st.files.filterNot { it.vaultId == vault.id } +
                                states.map { it.toEntry() }.sortedBy { it.path })
                        }
                    } catch (_: Exception) {
                    }
                }
            },
            onSessionRevoked = {
                kotlinx.coroutines.runBlocking { logoutInternal() }
            }
        )
        engines[vault.id] = newEngine
        update {
            val openVaults = (it.openVaults.filterNot { v -> v.id == vault.id } + vault)
            it.copy(
                phase = AppPhase.SYNC,
                selectedVault = vault,
                activeVaultId = vault.id,
                openVaults = openVaults,
                folderPath = root.absolutePath,
                folderPaths = it.folderPaths + (vault.id to root.absolutePath),
                files = it.files.filterNot { f -> f.vaultId == vault.id },
                syncStatus = "preparing",
                syncStatuses = it.syncStatuses + (vault.id to "preparing"),
                error = null
            )
        }
        newEngine.start()
        val states = database.syncDao().statesForVault(vault.id)
        update { s ->
            s.copy(files = s.files.filterNot { f -> f.vaultId == vault.id } +
                states.map { it.toEntry() }.sortedBy { it.path })
        }
        log("已开始同步: ${vault.name} -> ${root.absolutePath}")
    }

    private fun LocalSyncState.toEntry() = SyncFileEntry(
        fileId = fileId,
        vaultId = vaultId,
        path = path,
        revision = revision,
        deleted = isDeleted,
        sizeBytes = localSizeBytes,
        updatedAt = updatedAt
    )

    override suspend fun changeFolder(vaultId: String, newPath: String) {
        val vault = _state.value.vaults.firstOrNull { it.id == vaultId } ?: return
        // A vault unlocked earlier (key stored locally) can change its root without being open.
        val key = vaultKeys[vaultId] ?: loadVaultKey(vaultId) ?: return
        val path = newPath.trim()
        if (path.isEmpty()) return
        runBusy {
            secure.put("vault_root_" + vaultId, path)
            update { it.copy(folderPaths = it.folderPaths + (vaultId to path)) }
            openVaultInternal(vault, key)
        }
    }

    override fun stopVault(vaultId: String) {
        engines.remove(vaultId)?.stop()
        vaultKeys.remove(vaultId)
        update { s ->
            val open = s.openVaults.filterNot { it.id == vaultId }
            val nextActive = if (s.activeVaultId != vaultId) s.activeVaultId
                             else open.firstOrNull()?.id
            val nextVault = nextActive?.let { id -> open.firstOrNull { it.id == id } }
            s.copy(
                openVaults = open,
                activeVaultId = nextActive,
                selectedVault = nextVault,
                folderPath = nextActive?.let { id -> s.folderPaths[id] } ?: s.folderPath,
                syncStatus = nextActive?.let { id -> s.syncStatuses[id] } ?: "stopped",
                phase = if (open.isEmpty()) AppPhase.VAULTS else s.phase
            )
        }
        log("已停止同步: " + vaultId)
    }

    override fun setActiveVault(vaultId: String) {
        update { s ->
            if (s.activeVaultId == vaultId) return@update s
            val vault = s.openVaults.firstOrNull { it.id == vaultId } ?: return@update s
            s.copy(
                activeVaultId = vaultId,
                selectedVault = vault,
                folderPath = s.folderPaths[vaultId] ?: s.folderPath,
                syncStatus = s.syncStatuses[vaultId] ?: ""
            )
        }
    }

    override fun backToVaults() {
        // Engines keep running in the background; the vault list shows which ones
        // are syncing so the user can return to any of them.
        update { it.copy(phase = AppPhase.VAULTS, selectedVault = null) }
    }

    override fun clearError() {
        update { it.copy(error = null) }
    }

    override suspend fun purgeHistory(vault: VaultDto, mode: String, days: Int?, keepCount: Int?, dryRun: Boolean) {
        runBusy {
            val client = api ?: throw IllegalStateException("未登录")
            val resp = client.purge(
                vault.id,
                PurgeRequest(mode = mode, days = days, keepCount = keepCount, dryRun = dryRun)
            )
            log(
                if (dryRun) "预估清理 ${resp.deletedVersions} 个版本，可释放 ${resp.reclaimableBytes} 字节"
                else "已安排清理 ${resp.deletedVersions} 个版本，预计释放 ${resp.reclaimableBytes} 字节"
            )
            if (!dryRun) refreshVaultsInternal(client)
        }
    }

    override suspend fun updatePolicy(vault: VaultDto, retentionDays: Int, maxVersions: Int) {
        runBusy {
            val client = api ?: throw IllegalStateException("未登录")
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
            val client = api ?: throw IllegalStateException("未登录")
            client.deleteVault(vault.id)
            engines.remove(vault.id)?.stop()
            vaultKeys.remove(vault.id)
            secure.remove("vault_key_" + vault.id)
            secure.remove("vault_root_${vault.id}")
            saveUnlockedVaultIds(loadUnlockedVaultIds() - vault.id)
            refreshVaultsInternal(client)
            log("已删除 Vault: ${vault.name}")
        }
    }

    override suspend fun loadSessions() {
        runBusy {
            val client = api ?: return@runBusy
            val sessions = client.listSessions()
            update { it.copy(sessions = sessions) }
        }
    }

    override suspend fun revokeSession(sessionId: String) {
        runBusy {
            val client = api ?: return@runBusy
            client.revokeSession(sessionId)
            update { it.copy(sessions = it.sessions.filterNot { s -> s.id == sessionId }) }
            log("已吊销设备会话 $sessionId")
        }
    }

    override suspend fun retryVault(vaultId: String) {
        val vault = _state.value.vaults.firstOrNull { it.id == vaultId } ?: return
        val key = vaultKeys[vaultId] ?: loadVaultKey(vaultId) ?: return
        runBusy { openVaultInternal(vault, key) }
    }

    override suspend fun logout() {
        runBusy { logoutInternal() }
    }

    private suspend fun logoutInternal() {
        engines.values.forEach { it.stop() }
        engines.clear()
        vaultKeys.clear()
        val client = api
        if (client != null) {
            try {
                client.logout()
            } catch (_: Exception) {
            }
        }
        clearTokensSync()
        update {
            it.copy(
                phase = AppPhase.AUTH,
                vaults = emptyList(),
                selectedVault = null,
                openVaults = emptyList(),
                activeVaultId = null,
                folderPath = "",
                folderPaths = emptyMap(),
                files = emptyList(),
                sessions = emptyList(),
                syncStatus = "",
                syncStatuses = emptyMap(),
                events = emptyList(),
                unlockedVaultIds = emptySet()
            )
        }
    }

    override fun setLanguage(lang: String) {
        update { it.copy(language = lang) }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                secure.put("language", lang)
            } catch (_: Exception) {
            }
        }
    }

    override suspend fun renameVault(vault: VaultDto, newName: String) {
        val name = newName.trim()
        if (name.isEmpty() || name == vault.name) return
        runBusy {
            val client = api ?: throw IllegalStateException("未登录")
            client.patchVault(vault.id, PatchVaultRequest(name = name))
            refreshVaultsInternal(client)
            log("已重命名空间: " + vault.name + " -> " + name)
            // Restart the engine so events and the open list use the new name.
            if (engines.containsKey(vault.id)) {
                val key = vaultKeys[vault.id] ?: loadVaultKey(vault.id) ?: return@runBusy
                val updated = _state.value.vaults.firstOrNull { it.id == vault.id } ?: return@runBusy
                openVaultInternal(updated, key)
            }
        }
    }

    // Actions run on a controller-owned scope so that UI composables leaving the
    // composition (phase transitions cancel rememberCoroutineScope) cannot abort
    // long-running work such as engine startup or token persistence.
    private val actionScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
    )

    private suspend fun runBusy(block: suspend () -> Unit) {
        update { it.copy(busy = true, error = null) }
        try {
            actionScope.launch {
                try {
                    withContext(Dispatchers.IO) { block() }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Action-scope cancellation only happens on controller teardown.
                } catch (e: ApiException) {
                    update { it.copy(error = "${e.code}: ${e.message}") }
                } catch (e: Exception) {
                    update { it.copy(error = e.message ?: e::class.simpleName ?: "unknown error") }
                } finally {
                    update { it.copy(busy = false) }
                }
            }.join()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // The caller (UI rememberCoroutineScope) died mid-action; the work keeps
            // running on actionScope, so swallow the join cancellation here.
        }
    }
}
