package com.rsync.shared.app

import com.rsync.shared.protocol.SessionDto
import com.rsync.shared.protocol.VaultDto
import kotlinx.coroutines.flow.StateFlow

enum class AppPhase { LOADING, AUTH, VAULTS, SYNC }

data class SyncFileEntry(
    val fileId: String,
    val vaultId: String = "",
    val path: String,
    val revision: Long,
    val deleted: Boolean,
    val sizeBytes: Long,
    val updatedAt: Long
)

data class AppState(
    val phase: AppPhase = AppPhase.LOADING,
    val baseUrl: String = "http://127.0.0.1:8787",
    val deviceId: String = "",
    val email: String = "",
    val vaults: List<VaultDto> = emptyList(),
    val totalUsedBytes: Long = 0,
    val quotaBytes: Long = 0,
    val selectedVault: VaultDto? = null,
    val openVaults: List<VaultDto> = emptyList(),
    val activeVaultId: String? = null,
    val folderPath: String = "",
    val folderPaths: Map<String, String> = emptyMap(),
    val syncStatus: String = "",
    val syncStatuses: Map<String, String> = emptyMap(),
    val events: List<String> = emptyList(),
    val files: List<SyncFileEntry> = emptyList(),
    val sessions: List<SessionDto> = emptyList(),
    val audit: List<String> = emptyList(),
    val error: String? = null,
    val busy: Boolean = false,
    val recoveryKey: String? = null,
    val unlockedVaultIds: Set<String> = emptySet(),
    val language: String = "zh"
)

/** UI-facing controller contract shared between common Compose UI and platform implementations. */
interface RsyncController {
    val state: StateFlow<AppState>
    suspend fun initialize()
    fun setBaseUrl(url: String)
    suspend fun login(email: String, password: String, turnstileToken: String, deviceName: String)
    suspend fun register(email: String, password: String, turnstileToken: String, deviceName: String)
    suspend fun refreshVaults()
    suspend fun createVault(name: String, passphrase: String)
    suspend fun unlockAndOpen(vault: VaultDto, passphrase: String)
    suspend fun openWithStoredKey(vault: VaultDto)
    suspend fun changeFolder(vaultId: String, newPath: String)
    fun stopVault(vaultId: String)
    fun setActiveVault(vaultId: String)
    fun backToVaults()
    fun dismissRecoveryKey()
    fun clearError()
    suspend fun purgeHistory(vault: VaultDto, mode: String, days: Int? = null, keepCount: Int? = null, dryRun: Boolean = true)
    suspend fun updatePolicy(vault: VaultDto, retentionDays: Int, maxVersions: Int)
    suspend fun deleteVault(vault: VaultDto)
    suspend fun loadSessions()
    suspend fun revokeSession(sessionId: String)
    suspend fun retryVault(vaultId: String)
    suspend fun logout()
    fun setLanguage(lang: String)
    suspend fun renameVault(vault: VaultDto, newName: String)
}

expect fun createAppController(): RsyncController
