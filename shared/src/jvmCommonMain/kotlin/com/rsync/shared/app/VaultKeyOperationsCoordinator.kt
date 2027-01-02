package com.rsync.shared.app

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.RecoveryKey
import com.rsync.shared.network.ApiClient
import com.rsync.shared.protocol.PatchVaultRequest
import com.rsync.shared.protocol.VaultDto

/**
 * Coordinates vault creation, passphrase/recovery-key envelope rotations,
 * unlocking, policy updates, and renaming on behalf of [RsyncAppController].
 */
internal class VaultKeyOperationsCoordinator(
    private val getApi: () -> ApiClient?,
    private val getState: () -> AppState,
    private val update: ((AppState) -> AppState) -> Unit,
    private val keyEnvelopeService: (ApiClient) -> KeyEnvelopeService,
    private val getInMemoryVaultKey: (String) -> ByteArray?,
    private val storeVaultKey: suspend (vaultId: String, key: ByteArray) -> Unit,
    private val loadVaultKey: suspend (vaultId: String) -> ByteArray?,
    private val noteVaultKeyInfo: (vaultId: String, keyVersion: Int, hasRecovery: Boolean) -> Unit,
    private val clearPauseForExplicitOpen: () -> Unit,
    private val openVaultInternal: suspend (vault: VaultDto, key: ByteArray, navigateToSync: Boolean) -> Unit,
    private val isVaultEngineRunning: (String) -> Boolean,
    private val refreshVaults: suspend (ApiClient) -> Unit,
    private val errorKey: (key: String, arg: String?) -> String,
    private val log: (String) -> Unit
) {
    suspend fun createVault(name: String, passphrase: String): CreatedVaultInfo {
        if (passphrase.length < 8) throw AppErrorException("err_passphrase_too_short")
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        val created = keyEnvelopeService(client).createVault(
            name.trim().ifEmpty { "我的 Vault" },
            passphrase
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
                error = created.warningKey?.let { w -> errorKey(w, null) } ?: it.error
            )
        }
        refreshVaults(client)
        log("已创建 Vault: ${created.vault.name} (key_version=${created.keyVersion})")
        return CreatedVaultInfo(
            vault = created.vault,
            recoveryKeyDisplay = created.recoveryKeyDisplay,
            recoveryEnrolled = created.recoveryEnrolled,
            keyVersion = created.keyVersion,
            warningKey = created.warningKey
        )
    }

    fun acknowledgeRecoveryKey(vaultId: String) {
        update {
            if (it.pendingRecoveryKey?.vaultId == vaultId) {
                it.copy(pendingRecoveryKey = null)
            } else {
                it
            }
        }
    }

    suspend fun unlockAndOpen(vault: VaultDto, passphrase: String) {
        clearPauseForExplicitOpen()
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        // Unlocks and, for v1 / carried-over wraps, best-effort rotates
        // to a fresh AAD-bound envelope; upgrade failure is a warning,
        // never a blocked unlock.
        val outcome = keyEnvelopeService(client).unlockAndUpgrade(vault.id, passphrase)
        storeVaultKey(vault.id, outcome.vaultKey)
        noteVaultKeyInfo(vault.id, outcome.keyVersion, outcome.hasRecoveryEnvelope)
        openVaultInternal(vault, outcome.vaultKey, true)
        outcome.upgradeWarningKey?.let { warning ->
            update { it.copy(error = errorKey(warning, null)) }
            log("密钥信封升级未完成，下次解锁重试: ${vault.name}")
        }
    }

    suspend fun recoverWithRecoveryKey(
        vaultId: String,
        recoveryKey: String,
        newPassphrase: String
    ) {
        if (newPassphrase.length < 8) throw AppErrorException("err_passphrase_too_short")
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        val recovered = keyEnvelopeService(client)
            .recoverWithRecoveryKey(vaultId, recoveryKey, newPassphrase)
        try {
            storeVaultKey(vaultId, recovered.vaultKey)
        } finally {
            recovered.vaultKey.fill(0)
        }
        noteVaultKeyInfo(vaultId, recovered.keyVersion, true)
        refreshVaults(client)
        log("已用恢复密钥重置主口令: $vaultId")
    }

    suspend fun enrollRecoveryKey(vaultId: String, passphrase: String?) {
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        val key = getInMemoryVaultKey(vaultId) ?: loadVaultKey(vaultId)
            ?: throw AppErrorException("err_need_passphrase")
        val enrolled = keyEnvelopeService(client)
            .enrollRecoveryKey(vaultId, key, passphrase)
        noteVaultKeyInfo(vaultId, enrolled.keyVersion, true)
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

    suspend fun changePassphrase(
        vaultId: String,
        oldPassphrase: String,
        newPassphrase: String,
        recoveryKey: String?
    ) {
        if (newPassphrase.length < 8) throw AppErrorException("err_passphrase_too_short")
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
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

    suspend fun openWithStoredKey(vault: VaultDto) {
        clearPauseForExplicitOpen()
        val key = loadVaultKey(vault.id) ?: throw AppErrorException("err_need_passphrase")
        E2eeEngine.ensureInitialized()
        openVaultInternal(vault, key, true)
    }

    suspend fun updatePolicy(vault: VaultDto, retentionDays: Int, maxVersions: Int) {
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        client.patchVault(
            vault.id,
            PatchVaultRequest(retentionDays = retentionDays, maxVersions = maxVersions)
        )
        refreshVaults(client)
        log("已更新保留策略 ${vault.name}: ${retentionDays}天 / ${maxVersions}版本")
    }

    suspend fun renameVault(vault: VaultDto, trimmedName: String) {
        val client = getApi() ?: throw AppErrorException("err_not_logged_in")
        client.patchVault(vault.id, PatchVaultRequest(name = trimmedName))
        refreshVaults(client)
        log("已重命名空间: ${vault.name} -> $trimmedName")
        // Restart the engine so events and the open list use the new name.
        if (isVaultEngineRunning(vault.id)) {
            val key = getInMemoryVaultKey(vault.id) ?: loadVaultKey(vault.id)
                ?: throw AppErrorException("err_need_passphrase")
            val updated = getState().vaults.firstOrNull { it.id == vault.id }
                ?: throw AppErrorException("err_vault_not_found")
            openVaultInternal(updated, key, false)
        }
    }
}
