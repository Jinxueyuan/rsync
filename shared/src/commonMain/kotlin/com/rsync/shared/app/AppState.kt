package com.rsync.shared.app

import com.rsync.shared.protocol.SessionDto
import com.rsync.shared.protocol.VaultDto
import kotlinx.coroutines.flow.StateFlow

enum class AppPhase { LOADING, AUTH, VAULTS, SYNC }

/** Main-shell tabs. The controller owns the selection (single source of
 * truth in [AppState.selectedTab]); the UI only renders it, so a failed
 * action can never leave the UI on a tab the controller did not move to. */
enum class MainTab { SYNC, SPACES, DEVICES, SETTINGS }

/**
 * User-facing failure identified by a stable localization key instead of a
 * raw exception message. The controller stores [key] (plus optional [arg])
 * in [AppState.error]; the UI maps it through its string table, so server /
 * OS exception text is never shown verbatim and both languages work.
 */
class AppErrorException(val key: String, val arg: String? = null) : Exception(key)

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
    val selectedTab: MainTab = MainTab.SPACES,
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
    /** Number of foreground actions in flight; [busy] is derived from it. */
    val busyCount: Int = 0,
    val unlockedVaultIds: Set<String> = emptySet(),
    val language: String = "zh",
    /**
     * True when a stored session exists but the server could not be reached
     * at startup (network error / 5xx). Tokens are retained; the UI offers
     * a retry that re-runs initialize() instead of forcing a fresh login.
     */
    val offline: Boolean = false
) {
    val busy: Boolean get() = busyCount > 0
}

/** UI-facing controller contract shared between common Compose UI and platform implementations. */
interface RsyncController {
    val state: StateFlow<AppState>
    suspend fun initialize()
    /** Stops all engines and releases api/db/scopes. Idempotent. */
    fun close()
    /**
     * Locks all vaults: stops engines and deletes locally stored vault
     * keys (memory + secure store) while keeping the login session.
     * Reopening a vault afterwards requires the master passphrase.
     */
    suspend fun lockVaults()
    fun setBaseUrl(url: String)
    suspend fun login(email: String, password: String, turnstileToken: String, deviceName: String)
    suspend fun register(email: String, password: String, turnstileToken: String, deviceName: String)
    suspend fun refreshVaults(silent: Boolean = false)
    suspend fun createVault(name: String, passphrase: String)
    suspend fun unlockAndOpen(vault: VaultDto, passphrase: String)
    suspend fun openWithStoredKey(vault: VaultDto)
    suspend fun changeFolder(vaultId: String, newPath: String)
    fun stopVault(vaultId: String)
    fun setActiveVault(vaultId: String)
    /** Selects a main-shell tab (navigation's single source of truth). */
    fun selectTab(tab: MainTab)
    fun backToVaults()
    fun clearError()
    suspend fun purgeHistory(vault: VaultDto, mode: String, days: Int? = null, keepCount: Int? = null, dryRun: Boolean = true)
    suspend fun updatePolicy(vault: VaultDto, retentionDays: Int, maxVersions: Int)
    suspend fun deleteVault(vault: VaultDto)
    suspend fun loadSessions(silent: Boolean = false)
    suspend fun revokeSession(sessionId: String)
    suspend fun retryVault(vaultId: String)
    suspend fun logout()
    fun setLanguage(lang: String)
    suspend fun renameVault(vault: VaultDto, newName: String)
}

expect fun createAppController(): RsyncController
