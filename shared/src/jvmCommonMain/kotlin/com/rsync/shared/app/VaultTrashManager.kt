package com.rsync.shared.app

import com.rsync.shared.crypto.CryptoException
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.protocol.PurgeRequest
import com.rsync.shared.protocol.PurgeResponse
import com.rsync.shared.protocol.RestoreRequest
import com.rsync.shared.protocol.VaultDto
import kotlinx.coroutines.CancellationException

/**
 * Coordinates recycle-bin listing/pagination, restore (with path-conflict
 * handling), empty-trash, and history purge (with step-up refresh retry)
 * for [RsyncAppController].
 */
internal class VaultTrashManager(
    private val getApi: () -> ApiClient?,
    private val getState: () -> AppState,
    private val update: ((AppState) -> AppState) -> Unit,
    private val withVaultPathKeys: suspend (vaultId: String, block: (ByteArray, ByteArray) -> Any?) -> Any?,
    private val pullEngineNow: suspend (vaultId: String) -> Unit,
    private val syncBridgeNow: (vaultId: String) -> Unit,
    private val refreshVaults: suspend (ApiClient) -> Unit,
    private val log: (String) -> Unit
) {
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> withPathKeys(
        vaultId: String,
        block: (pathKey: ByteArray, pathMacKey: ByteArray) -> T
    ): T = withVaultPathKeys(vaultId) { pk, mac -> block(pk, mac) } as T

    /**
     * Runs a `/purge` call with one step-up refresh retry. When the
     * server refuses with `403 step_up_required` (stale access token),
     * the client refreshes once and retries; a second refusal surfaces
     * as `AppErrorException("err_step_up_required")`.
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

    suspend fun purgeHistory(
        vault: VaultDto,
        mode: String,
        days: Int?,
        keepCount: Int?,
        dryRun: Boolean
    ) {
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        if (vault.id in getState().deletedVaultIds) {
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
        if (!dryRun) refreshVaults(client)
    }

    suspend fun loadTrash(vaultId: String, append: Boolean) {
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        val current = getState()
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
        val entries = withPathKeys(vaultId) { pathKey, _ ->
            page.items.map { item ->
                TrashEntry(
                    fileId = item.fileId,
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

    suspend fun restoreTrashItem(vaultId: String, fileId: String, newPath: String?) {
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        val snapshot = getState()
        val entry = snapshot.trashItems.firstOrNull {
            it.fileId == fileId && snapshot.trashVaultId == vaultId
        } ?: throw AppErrorException("err_trash_item_gone")
        val renameTo = newPath?.trim()?.takeIf { it.isNotEmpty() && it != entry.path }
        val override = renameTo?.let { target ->
            try {
                withPathKeys(vaultId) { pathKey, pathMacKey ->
                    val normalized = E2eeEngine.normalizePath(target)
                    E2eeEngine.encryptPath(pathKey, vaultId, fileId, normalized) to
                        E2eeEngine.pathHash(pathMacKey, normalized)
                }
            } catch (_: CryptoException) {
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
                    deviceId = getState().deviceId
                )
            )
        } catch (e: ApiException) {
            if (e.code == "path_conflict") {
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
        pullEngineNow(vaultId)
        syncBridgeNow(vaultId)
        refreshVaults(client)
    }

    suspend fun emptyTrash(vaultId: String) {
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        val resp = try {
            purgeWithStepUpRetry(
                client,
                vaultId,
                PurgeRequest(mode = "deleted_only", dryRun = false)
            )
        } catch (e: AppErrorException) {
            if (e.key == "err_step_up_required") {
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
        refreshVaults(client)
    }

    companion object {
        const val TRASH_PAGE_SIZE = 50
    }
}
