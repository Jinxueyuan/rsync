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

/**
 * Recovery key awaiting user acknowledgement after creation/enrollment.
 * [displayKey] is a secret: the UI must show it once, let the user save
 * it, then call [RsyncController.acknowledgeRecoveryKey] so it leaves
 * state. [enrolled] false means the server did NOT store the recovery
 * envelope — the key does not work and the UI must say so prominently.
 */
data class PendingRecoveryKey(
    val vaultId: String,
    val displayKey: String,
    val enrolled: Boolean,
    val keyVersion: Int,
    val warningKey: String? = null
) {
    override fun toString(): String =
        "PendingRecoveryKey(vaultId=$vaultId, displayKey=***, enrolled=$enrolled, " +
            "keyVersion=$keyVersion, warningKey=$warningKey)"
}

/** Last known key-envelope facts per vault (updated on fetch/rotation). */
data class VaultKeyInfo(
    val keyVersion: Int,
    val hasRecoveryEnvelope: Boolean
)

/** Returned by createVault so the UI can present the recovery key. */
data class CreatedVaultInfo(
    val vault: VaultDto,
    val recoveryKeyDisplay: String,
    val recoveryEnrolled: Boolean,
    val keyVersion: Int,
    val warningKey: String? = null
) {
    override fun toString(): String =
        "CreatedVaultInfo(vault=${vault.id}, recoveryKeyDisplay=***, " +
            "recoveryEnrolled=$recoveryEnrolled, keyVersion=$keyVersion, warningKey=$warningKey)"
}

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
    val offline: Boolean = false,
    /** Server user id (auth response `user.id`); binds key-envelope AAD. */
    val userId: String = "",
    /** Recovery key to present once; cleared via acknowledgeRecoveryKey. */
    val pendingRecoveryKey: PendingRecoveryKey? = null,
    /** Known key_version / recovery-enrollment per vault id. */
    val vaultKeyInfo: Map<String, VaultKeyInfo> = emptyMap(),
    /** When true, vault keys are never persisted; passphrase required per launch. */
    val requirePassphraseOnStart: Boolean = false,
    /** Public-config fetch state for the address in [baseUrl]. */
    val serverConfigStatus: ServerConfigStatus = ServerConfigStatus.UNKNOWN,
    /** Normalized base URL [serverConfigStatus] refers to ("" = none yet). */
    val serverConfigBaseUrl: String = "",
    /**
     * Turnstile site key from `GET /api/v1/config`; meaningful only when
     * [serverConfigStatus] is LOADED. Null then means the deployer did
     * not configure Turnstile. Public value, safe to render/log.
     */
    val turnstileSiteKey: String? = null,
    /** Server requires email verification before a session exists. */
    val emailVerificationEnabled: Boolean = false,
    /**
     * Non-error auth notice localization key (e.g. registration succeeded
     * but the email must be verified first). Shown on the auth screen.
     */
    val authNotice: String? = null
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
    /**
     * Fetches `GET /api/v1/config` for the address currently in state
     * (cached per normalized address; failures degrade to manual token).
     * Safe to call on entering the auth screen / after the address
     * settles; never sends stored tokens.
     */
    suspend fun refreshServerConfig()
    suspend fun login(email: String, password: String, turnstileToken: String, deviceName: String)
    suspend fun register(email: String, password: String, turnstileToken: String, deviceName: String)
    suspend fun refreshVaults(silent: Boolean = false)
    /**
     * Creates a vault plus a recovery key, upgrading it to AAD v2.
     * Returns the recovery-key presentation data (also in
     * [AppState.pendingRecoveryKey]), or null when creation failed
     * (see [AppState.error]). Check `recoveryEnrolled` before telling
     * the user the key works.
     */
    suspend fun createVault(name: String, passphrase: String): CreatedVaultInfo?
    /** Clears [AppState.pendingRecoveryKey] after the user saved it. */
    fun acknowledgeRecoveryKey(vaultId: String)
    suspend fun unlockAndOpen(vault: VaultDto, passphrase: String)
    /**
     * Recovers [vaultId] with the recovery key and sets [newPassphrase]
     * as the new master passphrase. On success the vault key is stored
     * locally (openWithStoredKey works); the vault is not auto-opened.
     */
    suspend fun recoverWithRecoveryKey(vaultId: String, recoveryKey: String, newPassphrase: String)
    /**
     * Enrolls/replaces the recovery key of an unlocked vault; the new key
     * appears in [AppState.pendingRecoveryKey]. [passphrase] is optional
     * at key_version >= 2 and required while the vault is still v1.
     */
    suspend fun enrollRecoveryKey(vaultId: String, passphrase: String? = null)
    /**
     * Changes the master passphrase (recovery envelope preserved).
     * [recoveryKey] optionally fresh-wraps the recovery envelope too.
     */
    suspend fun changePassphrase(
        vaultId: String,
        oldPassphrase: String,
        newPassphrase: String,
        recoveryKey: String? = null
    )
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
    fun setRequirePassphraseOnStart(enabled: Boolean)
    suspend fun renameVault(vault: VaultDto, newName: String)
}

expect fun createAppController(): RsyncController
