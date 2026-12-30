package com.rsync.shared.app

import com.rsync.shared.crypto.Base64Url
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.SyncDatabase
import com.rsync.shared.db.defaultDatabaseFilePath
import com.rsync.shared.db.openSyncDatabase
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.network.StoredTokens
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
    private var engine: SyncEngine? = null
    private var currentVaultKey: ByteArray? = null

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
                val baseUrl = secure.get("base_url") ?: "http://127.0.0.1:8787"
                val deviceId = secure.get("device_id") ?: newDeviceId().also {
                    secure.put("device_id", it)
                }
                val access = secure.get("access_token")
                val refresh = secure.get("refresh_token")
                val sessionId = secure.get("session_id")
                val client = ApiClient(baseUrl)
                client.onTokensChanged = { t -> kotlinx.coroutines.runBlocking { persistTokens(t) } }
                if (access != null && refresh != null) {
                    client.loadTokens(StoredTokens(access, refresh, sessionId))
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
                api = client
                update {
                    it.copy(
                        phase = AppPhase.AUTH,
                        baseUrl = baseUrl,
                        deviceId = deviceId,
                        unlockedVaultIds = loadUnlockedVaultIds()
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
    }

    private suspend fun clearTokensSync() {
        secure.remove("access_token")
        secure.remove("refresh_token")
        secure.remove("session_id")
    }

    override fun setBaseUrl(url: String) {
        update { it.copy(baseUrl = url.trim().trimEnd('/')) }
    }

    private suspend fun ensureClient(): ApiClient {
        val current = api
        val state = _state.value
        if (current != null && current.baseUrl == state.baseUrl.trim().trimEnd('/')) return current
        current?.close()
        val client = ApiClient(state.baseUrl.trim().trimEnd('/'))
        client.onTokensChanged = { t -> kotlinx.coroutines.runBlocking { persistTokens(t) } }
        api = client
        secure.put("base_url", client.baseUrl)
        return client
    }

    override suspend fun login(email: String, password: String, turnstileToken: String, deviceName: String) {
        runBusy {
            val client = ensureClient()
            secure.put("base_url", client.baseUrl)
            val resp = client.login(
                email = email.trim(),
                password = password,
                turnstileToken = turnstileToken.ifBlank { "dev-bypass" },
                deviceId = _state.value.deviceId,
                deviceName = deviceName.ifBlank { "rsync desktop" }
            )
            secure.put("email", resp.user.email)
            update { it.copy(email = resp.user.email) }
            refreshVaultsInternal(client)
            update { it.copy(phase = AppPhase.VAULTS) }
        }
    }

    override suspend fun register(email: String, password: String, turnstileToken: String, deviceName: String) {
        runBusy {
            val client = ensureClient()
            secure.put("base_url", client.baseUrl)
            val resp = client.register(
                email = email.trim(),
                password = password,
                turnstileToken = turnstileToken.ifBlank { "dev-bypass" },
                deviceId = _state.value.deviceId,
                deviceName = deviceName.ifBlank { "rsync desktop" }
            )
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
            val recovery = E2eeEngine.generateRecoveryKey()
            storeVaultKey(vault.id, vaultKey)
            refreshVaultsInternal(client)
            update { it.copy(recoveryKey = recovery) }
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
        engine?.stop()
        engine = null
        currentVaultKey = vaultKey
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
                update { it.copy(syncStatus = event, events = (listOf(event) + it.events).take(50)) }
                kotlinx.coroutines.runBlocking {
                    try {
                        val states = database.syncDao().allStates()
                        update { s -> s.copy(files = states.map { it.toEntry() }.sortedBy { it.path }) }
                    } catch (_: Exception) {
                    }
                }
            },
            onSessionRevoked = {
                kotlinx.coroutines.runBlocking { logoutInternal() }
            }
        )
        engine = newEngine
        update {
            it.copy(
                phase = AppPhase.SYNC,
                selectedVault = vault,
                folderPath = root.absolutePath,
                files = emptyList(),
                events = emptyList(),
                syncStatus = "preparing",
                error = null
            )
        }
        newEngine.start()
        val states = database.syncDao().allStates()
        update { s -> s.copy(files = states.map { it.toEntry() }.sortedBy { it.path }) }
        log("已开始同步: ${vault.name} -> ${root.absolutePath}")
    }

    private fun LocalSyncState.toEntry() = SyncFileEntry(
        fileId = fileId,
        path = path,
        revision = revision,
        deleted = isDeleted,
        sizeBytes = localSizeBytes,
        updatedAt = updatedAt
    )

    override suspend fun changeFolder(newPath: String) {
        val vault = _state.value.selectedVault ?: return
        val key = currentVaultKey ?: return
        val path = newPath.trim()
        if (path.isEmpty()) return
        runBusy {
            secure.put("vault_root_${vault.id}", path)
            update { it.copy(folderPath = path) }
            openVaultInternal(vault, key)
        }
    }

    override fun stopSync() {
        engine?.stop()
        engine = null
        update { it.copy(syncStatus = "stopped") }
    }

    override fun backToVaults() {
        engine?.stop()
        engine = null
        currentVaultKey = null
        update { it.copy(phase = AppPhase.VAULTS, selectedVault = null, events = emptyList(), files = emptyList()) }
    }

    suspend fun regenerateRecoveryKey() {
        update { it.copy(recoveryKey = E2eeEngine.generateRecoveryKey()) }
    }

    override fun dismissRecoveryKey() {
        update { it.copy(recoveryKey = null) }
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
            secure.remove("vault_key_${vault.id}")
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

    override suspend fun retrySync() {
        val vault = _state.value.selectedVault ?: return
        val key = currentVaultKey ?: return
        runBusy { openVaultInternal(vault, key) }
    }

    override suspend fun logout() {
        runBusy { logoutInternal() }
    }

    private suspend fun logoutInternal() {
        engine?.stop()
        engine = null
        currentVaultKey = null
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
                folderPath = "",
                files = emptyList(),
                sessions = emptyList(),
                syncStatus = "",
                events = emptyList(),
                unlockedVaultIds = emptySet()
            )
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
