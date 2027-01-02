package com.rsync.shared.app

import com.rsync.shared.SecureStore
import com.rsync.shared.platformName
import com.rsync.shared.protocol.VaultDto
import com.rsync.shared.sync.SafBridge
import com.rsync.shared.sync.createSafBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages Android SAF bridge instances, persisted SAF URI bindings,
 * bridge event forwarding, and syncing-activity tracking for
 * [RsyncAppController]. On desktop, [createSafBridge] returns null so
 * all lifecycle operations are safe no-ops.
 */
internal class SafBridgeCoordinator(
    private val secure: SecureStore,
    private val actionScope: CoroutineScope,
    private val update: ((AppState) -> AppState) -> Unit,
    private val errorKey: (key: String, arg: String?) -> String,
    private val onActivityChanged: () -> Unit,
    private val log: (String) -> Unit
) {
    private val bridges = ConcurrentHashMap<String, SafBridge>()
    private val bridgeActivity = ConcurrentHashMap<String, Boolean>()
    private val bridgeActivityJobs = ConcurrentHashMap<String, Job>()

    fun safUriKey(vaultId: String): String = "vault_saf_uri_$vaultId"

    fun activeVaultIds(): Set<String> = bridgeActivity.filterValues { it }.keys

    fun clearActivity(vaultId: String) {
        bridgeActivityJobs.remove(vaultId)?.cancel()
        if (bridgeActivity.remove(vaultId) != null) onActivityChanged()
    }

    /** Stops and drops the SAF bridge of [vaultId], if any. Files stay put. */
    fun stopBridge(vaultId: String) {
        bridges.remove(vaultId)?.let { runCatching { it.stop() } }
        clearActivity(vaultId)
    }

    fun stopAllBridges() {
        bridges.values.forEach { runCatching { it.stop() } }
        bridges.clear()
        bridgeActivityJobs.values.forEach { it.cancel() }
        bridgeActivityJobs.clear()
        if (bridgeActivity.isNotEmpty()) {
            bridgeActivity.clear()
            onActivityChanged()
        }
    }

    fun syncNow(vaultId: String) {
        bridges[vaultId]?.syncNow()
    }

    fun syncAllNow() {
        bridges.values.forEach { runCatching { it.syncNow() } }
    }

    /** SAF tree URIs persisted for [vaultIds], as the state map shape. */
    suspend fun loadSafFolders(vaultIds: Collection<String>): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (id in vaultIds) {
            secure.get(safUriKey(id))?.takeIf { it.isNotBlank() }?.let { result[id] = it }
        }
        return result
    }

    /** Starts the SAF bridge for [vault] if a SAF URI is bound. */
    fun startBridgeIfBound(vault: VaultDto, safUri: String?, root: File) {
        if (safUri == null) return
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
                            onActivityChanged()
                        }
                    }
                }
                bridge.start()
            } else if (platformName() == "android") {
                update { it.copy(error = errorKey("err_warn_saf_unavailable", vault.name)) }
                log("SAF 目录不可用，镜像继续同步: ${vault.name}")
            }
        } catch (e: Exception) {
            bridges.remove(vault.id)
            clearActivity(vault.id)
            update { it.copy(error = errorKey("err_warn_saf", vault.name)) }
            log("SAF 桥启动失败，镜像继续同步: ${vault.name} ${e::class.simpleName}")
        }
    }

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
}
