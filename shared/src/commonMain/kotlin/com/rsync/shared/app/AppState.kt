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

/**
 * One recycle-bin entry with its path already decrypted locally.
 * [path] is null when decryption failed (wrong/corrupt key material for
 * this entry); the UI then shows a placeholder but restore-by-rename is
 * still possible. [currentRevision] is the file's current (tombstone)
 * revision, sent back as `expected_revision` on restore.
 */
data class TrashEntry(
    val fileId: String,
    val path: String?,
    val lastContentVersionId: String,
    val currentRevision: Long,
    val ciphertextBytes: Long,
    val deletedAt: Long
)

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
    /**
     * Vaults with sync work queued or running right now (engine
     * pull/push/scan/sync-now, SAF bridge round). This is the
     * authoritative "syncing" signal for the foreground-service
     * notification: [syncStatuses] only holds the last engine event,
     * which can read `ws:synced` while an upload is still in flight
     * (or `uploaded:<file>` long after the batch finished).
     */
    val syncingVaultIds: Set<String> = emptySet(),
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
    /**
     * Android background sync (foreground service) opt-in. Persisted;
     * when on, unlocked spaces keep syncing with the UI closed and are
     * reopened by the service after process death. No-op on desktop.
     */
    val backgroundSyncEnabled: Boolean = false,
    /** Start background sync after device boot (needs [backgroundSyncEnabled]). */
    val bootStartEnabled: Boolean = false,
    /**
     * Session-only pause: engines/bridges are stopped but spaces stay
     * open (keys retained) so resume needs no passphrase. Not persisted;
     * a fresh process starts unpaused.
     */
    val syncPaused: Boolean = false,
    /**
     * Android SAF tree URI per vault id (the user-picked real folder).
     * The engine still syncs a private mirror directory; a bridge keeps
     * mirror and SAF tree reconciled. Absent = no SAF folder for that
     * space. Persisted per vault.
     */
    val safFolders: Map<String, String> = emptyMap(),
    /** Public-config fetch state for the address in [baseUrl]. */
    val serverConfigStatus: ServerConfigStatus = ServerConfigStatus.UNKNOWN,
    /** Normalized base URL [serverConfigStatus] refers to ("" = none yet). */
    val serverConfigBaseUrl: String = "",
    /**
     * Turnstile site key from `GET /api/v1/config`; meaningful only when
     * [serverConfigStatus] is LOADED. Null then means only that the
     * deployer did not configure a site key for embedding — the server
     * may still enforce Turnstile. Public value, safe to render/log.
     */
    val turnstileSiteKey: String? = null,
    /** Server requires email verification before a session exists. */
    val emailVerificationEnabled: Boolean = false,
    /**
     * False only when the loaded server config explicitly closed
     * registration; the auth screen then disables the register entry.
     * Defaults true (unknown/older server: keep offering registration).
     */
    val registrationEnabled: Boolean = true,
    /**
     * Non-error auth notice localization key (e.g. registration succeeded
     * but the email must be verified first). Shown on the auth screen.
     */
    val authNotice: String? = null,
    /**
     * Vaults the server reported as terminally deleted (`410
     * vault_deleted`) this session. Their engines are stopped and they
     * must not be reopened/retried; the UI should present them as
     * deleted (local files are untouched). Cleared on logout/login.
     */
    val deletedVaultIds: Set<String> = emptySet(),
    /**
     * True when a step-up-gated operation (history purge, vault deletion,
     * key-envelope rotation) returned `403 step_up_required`: the UI
     * prompts for the account login password (`POST /auth/step-up`) so the
     * user can verify in-place and retry without signing out. Cleared on
     * successful step-up verification, dismissal, or a fresh login.
     */
    val stepUpRequired: Boolean = false,
    /**
     * True while uploads are paused after `413 quota_exceeded`
     * (details in the error banner / audit log). The UI should prompt
     * cleaning history versions; cleared when an upload succeeds again
     * or the vault list refreshes under quota.
     */
    val quotaExceeded: Boolean = false,
    /** Vault whose recycle bin [trashItems] belong to (null = not loaded). */
    val trashVaultId: String? = null,
    /** Loaded recycle-bin page(s) for [trashVaultId], newest deletion first. */
    val trashItems: List<TrashEntry> = emptyList(),
    /** Server reported more recycle-bin entries beyond [trashItems]. */
    val trashHasMore: Boolean = false,
    /**
     * File whose restore hit `409 path_conflict`: an active file already
     * occupies the original path. The UI opens rename-restore for it.
     */
    val trashConflictFileId: String? = null,
    /**
     * Vault whose trash purge was refused with `step_up_required`. The UI
     * prompts for password verification and offers a retry entry while set.
     */
    val trashStepUpRetryVaultId: String? = null,
    /**
     * Count of remote changes skipped under the poison-change policy per
     * vault in this session. Cleared when a manual full resync succeeds.
     */
    val skippedChangesByVault: Map<String, Int> = emptyMap()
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
    /**
     * Asks the server to resend the verification email. The endpoint
     * always succeeds generically (no account-existence leak), so the
     * resulting [AppState.authNotice] is worded conditionally.
     */
    suspend fun resendVerificationEmail(email: String)
    /**
     * Asks the server to mail a login-password reset link. Turnstile-gated
     * like login; always succeeds generically. Does not affect the E2EE
     * master passphrase.
     */
    suspend fun forgotPassword(email: String, turnstileToken: String)
    /**
     * Verifies the account login password via `POST /api/v1/auth/step-up`
     * to unlock step-up-gated operations for ~10 minutes without logging out.
     * Returns true when verification succeeded.
     */
    suspend fun stepUp(password: String): Boolean
    /** Dismisses the in-app step-up password prompt without verifying. */
    fun dismissStepUp()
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
    /**
     * Loads the recycle bin of an unlocked/open vault into
     * [AppState.trashItems] (paths decrypted locally). [append] fetches
     * the next page via the composite (deleted_at, file_id) cursor;
     * otherwise the list restarts from the newest deletion.
     */
    suspend fun loadTrash(vaultId: String, append: Boolean = false)
    /**
     * Restores a recycle-bin entry's last content version. [newPath]
     * non-blank restores under a different path (rename-restore, the
     * recovery for `path_conflict`); blank/null restores the original
     * path. On conflict [AppState.trashConflictFileId] is set.
     */
    suspend fun restoreTrashItem(vaultId: String, fileId: String, newPath: String? = null)
    /**
     * Permanently empties the recycle bin (`history/purge` mode
     * `deleted_only`). On `403 step_up_required`, sets
     * [AppState.stepUpRequired] and [AppState.trashStepUpRetryVaultId]
     * so the user can verify their account password and retry.
     */
    suspend fun emptyTrash(vaultId: String)
    suspend fun updatePolicy(vault: VaultDto, retentionDays: Int, maxVersions: Int)
    /**
     * Deletes the vault server-side, then tears down local engine/key/
     * state. Step-up gated: if the server refuses with `step_up_required`,
     * [AppState.stepUpRequired] is set for in-place password verification
     * and no local state is touched.
     */
    suspend fun deleteVault(vault: VaultDto)
    suspend fun loadSessions(silent: Boolean = false)
    suspend fun revokeSession(sessionId: String)
    suspend fun retryVault(vaultId: String)
    suspend fun logout()
    fun setLanguage(lang: String)
    fun setRequirePassphraseOnStart(enabled: Boolean)
    suspend fun renameVault(vault: VaultDto, newName: String)
    /**
     * Binds [vaultId] to the Android SAF tree at [treeUri] (null unbinds).
     * The engine keeps syncing its private mirror; a bridge reconciles
     * mirror <-> SAF tree. An open space is restarted in place so the
     * bridge takes effect immediately; a closed space only records the
     * setting. Unbinding deletes nothing: files stay in both the mirror
     * and the SAF folder.
     */
    suspend fun setSafFolder(vaultId: String, treeUri: String?)
    /** Persists the Android background-sync opt-in and starts/stops the service. */
    fun setBackgroundSyncEnabled(enabled: Boolean)
    /** Persists the start-after-boot opt-in (effective with background sync on). */
    fun setBootStartEnabled(enabled: Boolean)
    /** Immediate pull + local scan on every open space (and SAF bridge pass). */
    fun syncNow()
    /** Forces a full snapshot resync for [vaultId] to recover from skipped changes or state drift. */
    suspend fun forceFullResync(vaultId: String)
    /**
     * Pauses/resumes all syncing without closing spaces: pause stops
     * engines/bridges but keeps keys and the open list; resume reopens
     * each space in place. Session-only, not persisted.
     */
    fun setSyncPaused(paused: Boolean)
    /**
     * Background-service entry point: initializes if needed, then opens
     * every unlocked-but-closed space (stored key required) without
     * navigating the UI. No-op when background sync is off or paused.
     * Idempotent and safe to call repeatedly / concurrently.
     */
    suspend fun ensureBackgroundSync()
}

expect fun createAppController(): RsyncController
