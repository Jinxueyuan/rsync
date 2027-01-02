package com.rsync.shared.app

import com.rsync.shared.SecureStore
import com.rsync.shared.db.LocalSyncStateSummary
import com.rsync.shared.db.SyncDatabase
import com.rsync.shared.network.ApiClient
import com.rsync.shared.protocol.VaultDto
import com.rsync.shared.sync.SyncEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates [SyncEngine] instances, per-vault file list refresh coalescing,
 * folder/SAF rebinding, pause/resume, and background sync startup on behalf of
 * [RsyncAppController].
 */
internal class VaultEngineCoordinator(
    private val secure: SecureStore,
    private val actionScope: CoroutineScope,
    private val safBridges: SafBridgeCoordinator,
    private val isClosed: () -> Boolean,
    private val isInitializedOnce: () -> Boolean,
    private val initializeApp: suspend () -> Unit,
    private val getApi: () -> ApiClient?,
    private val getOrOpenDb: () -> SyncDatabase,
    private val getExistingDb: () -> SyncDatabase?,
    private val getState: () -> AppState,
    private val update: ((AppState) -> AppState) -> Unit,
    private val getInMemoryVaultKey: (String) -> ByteArray?,
    private val setInMemoryVaultKey: (String, ByteArray) -> Unit,
    private val removeAndZeroVaultKey: (String) -> Unit,
    private val loadVaultKey: suspend (String) -> ByteArray?,
    private val mirrorRootPath: suspend (String) -> String,
    private val validateVaultRoot: suspend (String, String) -> File,
    private val clearPauseForExplicitOpen: () -> Unit,
    private val notifyBackgroundSettings: (pausedOverride: Boolean?) -> Unit,
    private val refreshBackgroundServiceIfEnabled: () -> Unit,
    private val refreshVaultsInternal: suspend (ApiClient) -> Unit,
    private val onSessionRevoked: () -> Unit,
    private val onVaultDeleted: (String) -> Unit,
    private val errorKey: (String, String?) -> String,
    private val log: (String) -> Unit
) {
    private val engines = ConcurrentHashMap<String, SyncEngine>()
    private val engineActivityCounts = ConcurrentHashMap<String, Int>()
    private val fileRefreshJobs = ConcurrentHashMap<String, Job>()
    private val openMutex = Mutex()
    private val ensureMutex = Mutex()

    fun isRunning(vaultId: String): Boolean = engines.containsKey(vaultId)

    fun hasActiveEngines(): Boolean = engines.isNotEmpty()

    fun pullEngineNow(vaultId: String) {
        engines[vaultId]?.let { engine ->
            actionScope.launch {
                runCatching { engine.pullNow() }
            }
        }
    }

    suspend fun pullEngineNowSuspend(vaultId: String) {
        engines[vaultId]?.pullNow()
    }

    fun publishSyncingVaults() {
        val active = engineActivityCounts.keys.toSet() + safBridges.activeVaultIds()
        update { s ->
            if (s.syncingVaultIds == active) s else s.copy(syncingVaultIds = active)
        }
    }

    fun clearEngineActivity(vaultId: String) {
        if (engineActivityCounts.remove(vaultId) != null) publishSyncingVaults()
    }

    fun stopEngine(vaultId: String): Boolean {
        val engine = engines.remove(vaultId)
        clearEngineActivity(vaultId)
        if (engine != null) {
            runCatching { engine.stop() }
            return true
        }
        return false
    }

    fun stopAllEngines() {
        val snapshot = engines.values.toList()
        engines.clear()
        engineActivityCounts.clear()
        publishSyncingVaults()
        snapshot.forEach { runCatching { it.stop() } }
    }

    fun cancelFileRefresh(vaultId: String) {
        fileRefreshJobs.remove(vaultId)?.cancel()
    }

    fun cancelAllFileRefreshes() {
        fileRefreshJobs.values.forEach { it.cancel() }
        fileRefreshJobs.clear()
    }

    suspend fun openVaultInternal(
        vault: VaultDto,
        vaultKey: ByteArray,
        rootOverride: String? = null,
        navigateToSync: Boolean = true,
        preserveNavigation: Boolean = false
    ) {
        openMutex.withLock {
            openVaultInternalLocked(vault, vaultKey, rootOverride, navigateToSync, preserveNavigation)
        }
        refreshBackgroundServiceIfEnabled()
    }

    private suspend fun openVaultInternalLocked(
        vault: VaultDto,
        vaultKey: ByteArray,
        rootOverride: String?,
        navigateToSync: Boolean,
        preserveNavigation: Boolean
    ) {
        if (vault.id in getState().deletedVaultIds) {
            throw AppErrorException("err_vault_deleted", vault.name)
        }
        val safUri = secure.get(safBridges.safUriKey(vault.id))?.takeIf { it.isNotBlank() }
        val root = validateVaultRoot(vault.id, rootOverride ?: mirrorRootPath(vault.id))
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
            throw AppErrorException("err_folder_create_failed", root.path)
        }
        if (!root.canWrite()) {
            throw AppErrorException("err_folder_not_writable", root.path)
        }
        safBridges.stopBridge(vault.id)
        stopEngine(vault.id)
        setInMemoryVaultKey(vault.id, vaultKey)
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        val database = getOrOpenDb()
        val engineRef = AtomicReference<SyncEngine?>(null)
        val newEngine = SyncEngine(
            vaultId = vault.id,
            vaultName = vault.name,
            rootDir = root,
            deviceId = getState().deviceId,
            api = client,
            db = database,
            vaultKey = vaultKey,
            onEvent = { event ->
                val tagged = ("[" + vault.name + "] " + event).let {
                    if (it.length > 240) it.take(237) + "..." else it
                }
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
            onSessionRevoked = onSessionRevoked,
            onVaultDeleted = { onVaultDeleted(vault.id) }
        )
        engineRef.set(newEngine)
        engines[vault.id] = newEngine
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
        safBridges.startBridgeIfBound(vault, safUri, root)
        if (getState().syncPaused) {
            safBridges.stopBridge(vault.id)
            stopEngine(vault.id)
            update { s ->
                s.copy(syncStatuses = s.syncStatuses + (vault.id to "paused"))
            }
        }
        val states = database.syncDao().stateSummariesForVault(vault.id)
        update { s ->
            s.copy(
                files = s.files.filterNot { f -> f.vaultId == vault.id } +
                    states.map { it.toEntry() }.sortedBy { it.path }
            )
        }
        log("已开始同步: ${vault.name}")
    }

    fun scheduleFileListRefresh(vaultId: String, database: SyncDatabase) {
        if (isClosed()) return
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

    suspend fun changeFolder(vaultId: String, newPath: String) {
        clearPauseForExplicitOpen()
        val vault = getState().vaults.firstOrNull { it.id == vaultId }
            ?: throw AppErrorException("err_vault_not_found")
        val key = getInMemoryVaultKey(vaultId) ?: loadVaultKey(vaultId)
            ?: throw AppErrorException("err_need_passphrase")
        val root = validateVaultRoot(vaultId, newPath)
        openVaultInternal(vault, key, rootOverride = root.path, navigateToSync = false)
        secure.put("vault_root_" + vaultId, root.path)
        update {
            it.copy(
                folderPaths = it.folderPaths +
                    (vaultId to (it.safFolders[vaultId] ?: root.path))
            )
        }
    }

    fun stopVault(vaultId: String) {
        safBridges.stopBridge(vaultId)
        val wasOpen = stopEngine(vaultId) ||
            getState().openVaults.any { it.id == vaultId }
        removeAndZeroVaultKey(vaultId)
        cancelFileRefresh(vaultId)
        if (!wasOpen) {
            update { it.copy(error = errorKey("err_vault_not_open", null)) }
            return
        }
        update { s ->
            val open = s.openVaults.filterNot { it.id == vaultId }
            val nextActive = if (s.activeVaultId != vaultId) s.activeVaultId else open.firstOrNull()?.id
            val nextVault = nextActive?.let { id -> open.firstOrNull { it.id == id } }
            s.copy(
                openVaults = open,
                activeVaultId = nextActive,
                selectedVault = nextVault,
                files = s.files.filterNot { it.vaultId == vaultId },
                skippedChangesByVault = s.skippedChangesByVault - vaultId,
                syncStatuses = s.syncStatuses - vaultId,
                folderPath = nextActive?.let { id -> s.folderPaths[id] } ?: "",
                syncStatus = nextActive?.let { id -> s.syncStatuses[id] } ?: "",
                phase = if (open.isEmpty()) AppPhase.VAULTS else s.phase,
                selectedTab = if (open.isEmpty()) MainTab.SPACES else s.selectedTab
            )
        }
        log("已停止同步: $vaultId")
    }

    suspend fun setSafFolder(vaultId: String, treeUri: String?) {
        val vault = getState().vaults.firstOrNull { it.id == vaultId }
            ?: getState().openVaults.firstOrNull { it.id == vaultId }
            ?: throw AppErrorException("err_vault_not_found")
        val uri = treeUri?.trim()?.takeIf { it.isNotEmpty() }
        val isOpen = getState().openVaults.any { it.id == vaultId }
        val restartKey = if (isOpen && !getState().syncPaused) {
            getInMemoryVaultKey(vaultId) ?: loadVaultKey(vaultId)
                ?: throw AppErrorException("err_need_passphrase")
        } else {
            null
        }
        val key = safBridges.safUriKey(vaultId)
        if (uri != null) secure.put(key, uri) else secure.remove(key)
        val displayFolder = uri ?: mirrorRootPath(vaultId)
        update { s ->
            s.copy(
                safFolders = if (uri != null) s.safFolders + (vaultId to uri) else s.safFolders - vaultId,
                folderPaths = s.folderPaths + (vaultId to displayFolder),
                folderPath = if (s.activeVaultId == vaultId) displayFolder else s.folderPath
            )
        }
        if (restartKey != null) {
            openVaultInternal(vault, restartKey, navigateToSync = false, preserveNavigation = true)
        }
        log(
            if (uri != null) "已绑定 SAF 目录: ${vault.name}"
            else "已解除 SAF 目录（文件保留在镜像与 SAF 目录中）: ${vault.name}"
        )
    }

    suspend fun forceFullResyncBody(vaultId: String) {
        val engine = engines[vaultId] ?: return
        val ok = withContext(Dispatchers.IO) { engine.forceFullResync() }
        if (ok) {
            update { s -> s.copy(skippedChangesByVault = s.skippedChangesByVault - vaultId) }
            safBridges.syncNow(vaultId)
            getExistingDb()?.let { scheduleFileListRefresh(vaultId, it) }
            getApi()?.let { refreshVaultsInternal(it) }
            log("已完成全量快照校准")
        } else {
            log("全量快照校准未完成，请稍后重试")
        }
    }

    fun syncNow() {
        if (getState().syncPaused) {
            log("同步已暂停，未执行立即同步")
            return
        }
        engines.values.forEach { runCatching { it.syncNow() } }
        safBridges.syncAllNow()
        if (engines.isEmpty() && getState().backgroundSyncEnabled) {
            actionScope.launch { ensureBackgroundSync() }
        }
        log("已触发立即同步")
    }

    fun setSyncPaused(paused: Boolean) {
        if (getState().syncPaused == paused) {
            notifyBackgroundSettings(null)
            return
        }
        update { it.copy(syncPaused = paused) }
        notifyBackgroundSettings(null)
        if (paused) {
            safBridges.stopAllBridges()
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

    private suspend fun resumePausedVaults() {
        for (vault in getState().openVaults) {
            if (getState().syncPaused || isClosed()) return
            if (engines.containsKey(vault.id)) continue
            val key = getInMemoryVaultKey(vault.id) ?: loadVaultKey(vault.id)
            if (key == null) {
                log("恢复同步需要主口令: ${vault.name}")
                continue
            }
            try {
                openVaultInternal(vault, key, navigateToSync = false, preserveNavigation = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("恢复同步失败: ${vault.name} ${e::class.simpleName}")
            }
        }
        refreshBackgroundServiceIfEnabled()
    }

    suspend fun ensureBackgroundSync() {
        if (isClosed()) return
        if (!isInitializedOnce()) {
            initializeApp()
            var waitedMs = 0
            while (!isInitializedOnce() && waitedMs < ENSURE_INIT_WAIT_MS) {
                delay(100)
                waitedMs += 100
            }
        } else if (getState().offline && getState().backgroundSyncEnabled) {
            initializeApp()
        }
        val state = getState()
        if (!state.backgroundSyncEnabled || state.syncPaused) return
        if (!ensureMutex.tryLock()) return
        try {
            for (vaultId in getState().unlockedVaultIds) {
                if (getState().syncPaused || isClosed()) break
                if (vaultId in getState().deletedVaultIds) continue
                if (engines.containsKey(vaultId)) continue
                if (getState().openVaults.any { it.id == vaultId }) continue
                val vault = getState().vaults.firstOrNull { it.id == vaultId } ?: continue
                val key = loadVaultKey(vaultId) ?: continue
                try {
                    openVaultInternal(vault, key, navigateToSync = false, preserveNavigation = true)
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

    private fun LocalSyncStateSummary.toEntry() = SyncFileEntry(
        fileId = fileId,
        vaultId = vaultId,
        path = path,
        revision = revision,
        deleted = isDeleted,
        sizeBytes = localSizeBytes,
        updatedAt = updatedAt
    )

    companion object {
        const val FILE_REFRESH_COALESCE_MS = 200L
        const val ENSURE_INIT_WAIT_MS = 30_000
    }
}
