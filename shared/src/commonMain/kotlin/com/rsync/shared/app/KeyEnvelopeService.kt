package com.rsync.shared.app

import com.rsync.shared.crypto.CryptoException
import com.rsync.shared.crypto.Digest
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.KeyEnvelopeDto
import com.rsync.shared.crypto.RecoveryKey
import com.rsync.shared.network.ApiException
import com.rsync.shared.network.isKeyEnvelopeRotationUnsupported
import com.rsync.shared.protocol.VaultDto
import kotlinx.coroutines.CancellationException

/** Server operations the key-envelope flows need; faked in tests. */
interface KeyEnvelopeApi {
    suspend fun createVault(name: String, envelope: KeyEnvelopeDto): VaultDto
    suspend fun getKeyEnvelope(vaultId: String): KeyEnvelopeDto
    /** CAS rotation; returns the envelope the server stored (echo). */
    suspend fun putKeyEnvelope(
        vaultId: String,
        expectedKeyVersion: Int,
        envelope: KeyEnvelopeDto
    ): KeyEnvelopeDto
}

/**
 * Local monotonic pin of the highest key_version seen per vault. The wrap
 * AAD binds vault/user, but unwrap accepts AAD from older versions for
 * carried-over wraps (see E2eeEngine.aadCandidates), so a server replaying
 * a whole older envelope would otherwise resurrect an old passphrase /
 * recovery key. The pin rejects any envelope older than one this device
 * has already seen. A brand-new device has no pin and necessarily trusts
 * the first envelope it is shown.
 */
interface KeyVersionPinStore {
    suspend fun pinnedKeyVersion(vaultId: String): Int?
    suspend fun pinKeyVersion(vaultId: String, keyVersion: Int)
}

/** Warning localization keys surfaced via AppState / result objects. */
object KeyEnvelopeWarnings {
    /** Server did not store the recovery envelope; the shown key does NOT work. */
    const val RECOVERY_NOT_SUPPORTED = "err_recovery_not_supported"
    /** Could not verify the server stored the recovery envelope. */
    const val RECOVERY_VERIFY_FAILED = "err_recovery_verify_failed"
    /** Server lacks PUT key-envelope; vault stays at key_version 1 for now. */
    const val UPGRADE_UNSUPPORTED = "err_key_envelope_upgrade_unsupported"
    /** AAD v2 upgrade failed; will retry on next passphrase unlock. */
    const val UPGRADE_FAILED = "err_key_envelope_upgrade_failed"
}

/**
 * Recovery-key / AAD-v2 / passphrase-rotation flows on top of
 * [KeyEnvelopeApi]. See docs/key-envelope-v2.md for the full design,
 * including why creation is POST (v1) followed by an immediate CAS
 * rotation to v2 (the server assigns vault_id, so the AAD cannot be
 * computed in the create request).
 */
class KeyEnvelopeService(
    private val api: KeyEnvelopeApi,
    private val userIdProvider: () -> String?,
    private val pins: KeyVersionPinStore
) {
    class CreatedVault(
        val vault: VaultDto,
        /** Caller owns this key (store it, then wipe its own copy). */
        val vaultKey: ByteArray,
        /** Grouped recovery-key string to show the user exactly once. */
        val recoveryKeyDisplay: String,
        /** True only when the server verifiably stored the recovery envelope. */
        val recoveryEnrolled: Boolean,
        val keyVersion: Int,
        /** Localization key when something degraded; null on the happy path. */
        val warningKey: String?
    ) {
        override fun toString(): String =
            "CreatedVault(vault=${vault.id}, recoveryKeyDisplay=***, " +
                "recoveryEnrolled=$recoveryEnrolled, keyVersion=$keyVersion, warningKey=$warningKey)"
    }

    class UnlockOutcome(
        val vaultKey: ByteArray,
        val keyVersion: Int,
        val hasRecoveryEnvelope: Boolean,
        /** Non-blocking upgrade problem (localization key), if any. */
        val upgradeWarningKey: String?
    ) {
        override fun toString(): String =
            "UnlockOutcome(vaultKey=***, keyVersion=$keyVersion, " +
                "hasRecoveryEnvelope=$hasRecoveryEnvelope, upgradeWarningKey=$upgradeWarningKey)"
    }

    class RotationOutcome(
        val keyVersion: Int,
        val hasRecoveryEnvelope: Boolean
    )

    class EnrolledRecoveryKey(
        val recoveryKeyDisplay: String,
        val keyVersion: Int
    ) {
        override fun toString(): String =
            "EnrolledRecoveryKey(recoveryKeyDisplay=***, keyVersion=$keyVersion)"
    }

    class RecoveredVault(
        val vaultKey: ByteArray,
        val keyVersion: Int
    ) {
        override fun toString(): String =
            "RecoveredVault(vaultKey=***, keyVersion=$keyVersion)"
    }

    /**
     * Creates a vault with a fresh recovery key and upgrades it to AAD v2.
     *
     * Sequence: generate VaultKey + recovery key -> POST v1 envelope with
     * both wraps (empty AAD; vault_id not yet known) -> GET envelope to
     * verify the server actually stored the recovery fields (old servers
     * silently drop unknown fields, which must never pass unnoticed) ->
     * PUT CAS to v2 with fresh AAD-bound wraps.
     *
     * Degradation is explicit, never silent: [CreatedVault.warningKey] is
     * set and [CreatedVault.recoveryEnrolled] is false when the recovery
     * envelope did not land, and the vault simply stays at v1 (unlock will
     * retry the upgrade) when PUT rotation is unsupported/fails.
     */
    suspend fun createVault(name: String, passphrase: String): CreatedVault {
        E2eeEngine.ensureInitialized()
        val vaultKey = E2eeEngine.generateVaultKey()
        val recovery = RecoveryKey.generate()
        try {
            val v1 = E2eeEngine.createKeyEnvelope(
                passphrase, vaultKey, recoveryRawKey = recovery.rawKey
            )
            var warning: String? = null
            var recoverySubmitted = true
            val vault = try {
                api.createVault(name, v1)
            } catch (e: ApiException) {
                // An old server with strict unknown-field rejection refuses
                // the recovery fields with 400. Retry once without them so
                // vault creation still works there, but tell the user the
                // recovery key is NOT enrolled instead of pretending.
                if (e.status != 400) throw e
                recoverySubmitted = false
                warning = KeyEnvelopeWarnings.RECOVERY_NOT_SUPPORTED
                api.createVault(
                    name,
                    v1.copy(recoveryWrappedVaultKey = null, recoveryWrapNonce = null)
                )
            }
            pins.pinKeyVersion(vault.id, v1.keyVersion)

            var recoveryEnrolled = false
            if (recoverySubmitted) {
                try {
                    val stored = api.getKeyEnvelope(vault.id)
                    checkPin(vault.id, stored)
                    recoveryEnrolled =
                        stored.recoveryWrappedVaultKey == v1.recoveryWrappedVaultKey &&
                            stored.recoveryWrapNonce == v1.recoveryWrapNonce
                    if (!recoveryEnrolled) {
                        warning = KeyEnvelopeWarnings.RECOVERY_NOT_SUPPORTED
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warning = KeyEnvelopeWarnings.RECOVERY_VERIFY_FAILED
                }
            }

            // Immediate CAS upgrade to AAD v2 now that vault_id is known.
            var keyVersion = v1.keyVersion
            val userId = userIdProvider()
            if (userId.isNullOrEmpty()) {
                if (warning == null) warning = KeyEnvelopeWarnings.UPGRADE_FAILED
            } else {
                try {
                    val v2 = E2eeEngine.buildKeyEnvelope(
                        passphrase = passphrase,
                        vaultKey = vaultKey,
                        keyVersion = E2eeEngine.AAD_KEY_VERSION,
                        vaultId = vault.id,
                        userId = userId,
                        recoveryRawKey = if (recoveryEnrolled) recovery.rawKey else null
                    )
                    val stored = api.putKeyEnvelope(vault.id, v1.keyVersion, v2)
                    if (recoveryEnrolled &&
                        (stored.recoveryWrappedVaultKey != v2.recoveryWrappedVaultKey ||
                            stored.recoveryWrapNonce != v2.recoveryWrapNonce)
                    ) {
                        // Rotation landed but the recovery envelope did not:
                        // the displayed key would not work. Say so.
                        recoveryEnrolled = false
                        warning = KeyEnvelopeWarnings.RECOVERY_NOT_SUPPORTED
                    }
                    keyVersion = stored.keyVersion
                    pins.pinKeyVersion(vault.id, keyVersion)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    if (warning == null) {
                        warning = if (e.isKeyEnvelopeRotationUnsupported()) {
                            KeyEnvelopeWarnings.UPGRADE_UNSUPPORTED
                        } else {
                            KeyEnvelopeWarnings.UPGRADE_FAILED
                        }
                    }
                } catch (e: Exception) {
                    if (warning == null) warning = KeyEnvelopeWarnings.UPGRADE_FAILED
                }
            }
            return CreatedVault(
                vault = vault,
                vaultKey = vaultKey,
                recoveryKeyDisplay = recovery.display,
                recoveryEnrolled = recoveryEnrolled,
                keyVersion = keyVersion,
                warningKey = warning
            )
        } catch (e: Throwable) {
            vaultKey.fill(0)
            throw e
        } finally {
            recovery.rawKey.fill(0)
        }
    }

    /**
     * Passphrase unlock plus best-effort self-healing rotation: a v1
     * envelope, or a wrap carried over from an older key_version, is
     * fresh-wrapped at key_version+1 with AAD binding (recovery envelope
     * carried verbatim). Failure never blocks the unlock; the next unlock
     * retries.
     */
    suspend fun unlockAndUpgrade(vaultId: String, passphrase: String): UnlockOutcome {
        E2eeEngine.ensureInitialized()
        val envelope = fetchChecked(vaultId)
        val userId = requireUserIdFor(envelope)
        val result = E2eeEngine.unlockVaultKeyDetailed(passphrase, envelope, vaultId, userId)
        var keyVersion = envelope.keyVersion
        var hasRecovery = envelope.hasRecoveryEnvelope
        var warning: String? = null
        if (result.needsRewrap) {
            val uid = userIdProvider()
            if (uid.isNullOrEmpty()) {
                warning = KeyEnvelopeWarnings.UPGRADE_FAILED
            } else {
                try {
                    val next = E2eeEngine.buildKeyEnvelope(
                        passphrase = passphrase,
                        vaultKey = result.vaultKey,
                        keyVersion = envelope.keyVersion + 1,
                        vaultId = vaultId,
                        userId = uid,
                        carryRecoveryFrom = envelope
                    )
                    val stored = api.putKeyEnvelope(vaultId, envelope.keyVersion, next)
                    keyVersion = stored.keyVersion
                    hasRecovery = stored.hasRecoveryEnvelope
                    pins.pinKeyVersion(vaultId, keyVersion)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    warning = if (e.isKeyEnvelopeRotationUnsupported()) {
                        KeyEnvelopeWarnings.UPGRADE_UNSUPPORTED
                    } else {
                        KeyEnvelopeWarnings.UPGRADE_FAILED
                    }
                } catch (e: Exception) {
                    warning = KeyEnvelopeWarnings.UPGRADE_FAILED
                }
            }
        }
        return UnlockOutcome(result.vaultKey, keyVersion, hasRecovery, warning)
    }

    /**
     * Changes the master passphrase. The VaultKey (and therefore all
     * content) is unchanged; the recovery envelope is carried over
     * verbatim, or fresh-wrapped when [recoveryRawKey] is supplied.
     * Verifies [oldPassphrase] against the current envelope first.
     */
    suspend fun changePassphrase(
        vaultId: String,
        oldPassphrase: String,
        newPassphrase: String,
        recoveryRawKey: ByteArray? = null
    ): RotationOutcome {
        E2eeEngine.ensureInitialized()
        val stored = rotate(vaultId) { current ->
            val userId = requireUserIdFor(current)
            val unlocked = E2eeEngine.unlockVaultKeyDetailed(
                oldPassphrase, current, vaultId, userId
            )
            try {
                E2eeEngine.buildKeyEnvelope(
                    passphrase = newPassphrase,
                    vaultKey = unlocked.vaultKey,
                    keyVersion = current.keyVersion + 1,
                    vaultId = vaultId,
                    userId = requireUserId(),
                    recoveryRawKey = recoveryRawKey,
                    carryRecoveryFrom = current
                )
            } finally {
                unlocked.vaultKey.fill(0)
            }
        }
        return RotationOutcome(stored.keyVersion, stored.hasRecoveryEnvelope)
    }

    /**
     * Enrolls (or replaces) the recovery key for an already-unlocked vault.
     * [vaultKey] is the unlocked VaultKey. When [passphrase] is given it is
     * verified against the current envelope and the passphrase wrap is
     * fresh-wrapped; without it the passphrase wrap is carried verbatim,
     * which is only possible at key_version >= 2 (a v1 wrap has no AAD and
     * must not be carried into a v2 envelope — unlock with the passphrase
     * first, which auto-upgrades, or pass the passphrase here).
     */
    suspend fun enrollRecoveryKey(
        vaultId: String,
        vaultKey: ByteArray,
        passphrase: String? = null
    ): EnrolledRecoveryKey {
        E2eeEngine.ensureInitialized()
        val recovery = RecoveryKey.generate()
        try {
            val stored = rotate(vaultId) { current ->
                val userId = requireUserId()
                if (passphrase != null) {
                    val unlocked = E2eeEngine.unlockVaultKeyDetailed(
                        passphrase, current, vaultId, requireUserIdFor(current)
                    )
                    val matches = Digest.constantTimeEquals(unlocked.vaultKey, vaultKey)
                    unlocked.vaultKey.fill(0)
                    if (!matches) {
                        throw CryptoException("passphrase does not match this vault")
                    }
                    E2eeEngine.buildKeyEnvelope(
                        passphrase = passphrase,
                        vaultKey = vaultKey,
                        keyVersion = current.keyVersion + 1,
                        vaultId = vaultId,
                        userId = userId,
                        recoveryRawKey = recovery.rawKey
                    )
                } else {
                    if (current.keyVersion == E2eeEngine.LEGACY_KEY_VERSION) {
                        throw AppErrorException("err_recovery_enroll_needs_passphrase")
                    }
                    val (wrapped, nonce) = E2eeEngine.wrapVaultKeyWithRecoveryKey(
                        recovery.rawKey, vaultKey, current.keyVersion + 1, vaultId, userId
                    )
                    current.copy(
                        keyVersion = current.keyVersion + 1,
                        recoveryWrappedVaultKey = wrapped,
                        recoveryWrapNonce = nonce
                    )
                }
            }
            if (!stored.hasRecoveryEnvelope) {
                throw ApiException(
                    0, "recovery_envelope_dropped",
                    "服务器未保存恢复密钥信封，恢复密钥未生效"
                )
            }
            return EnrolledRecoveryKey(recovery.display, stored.keyVersion)
        } finally {
            recovery.rawKey.fill(0)
        }
    }

    /**
     * Recovers a vault with the recovery key and sets a new master
     * passphrase. Both wraps are fresh-wrapped at key_version+1 (the
     * recovery key itself stays valid). Returns the VaultKey so the caller
     * can store/open the vault.
     */
    suspend fun recoverWithRecoveryKey(
        vaultId: String,
        recoveryKeyInput: String,
        newPassphrase: String
    ): RecoveredVault {
        E2eeEngine.ensureInitialized()
        val rawKey = RecoveryKey.decode(recoveryKeyInput)
        var recoveredKey: ByteArray? = null
        try {
            val stored = rotate(vaultId) { current ->
                if (!current.hasRecoveryEnvelope) {
                    throw AppErrorException("err_no_recovery_envelope")
                }
                val unlocked = E2eeEngine.unlockVaultKeyWithRecoveryKey(
                    rawKey, current, vaultId, requireUserIdFor(current)
                )
                recoveredKey?.fill(0)
                recoveredKey = unlocked.vaultKey
                E2eeEngine.buildKeyEnvelope(
                    passphrase = newPassphrase,
                    vaultKey = unlocked.vaultKey,
                    keyVersion = current.keyVersion + 1,
                    vaultId = vaultId,
                    userId = requireUserId(),
                    recoveryRawKey = rawKey
                )
            }
            return RecoveredVault(
                recoveredKey ?: throw CryptoException("recovery failed"),
                stored.keyVersion
            )
        } catch (e: Throwable) {
            recoveredKey?.fill(0)
            throw e
        } finally {
            rawKey.fill(0)
        }
    }

    /**
     * Fetch -> build -> CAS PUT, with one refetch-and-rebuild retry on 409
     * (another device rotated in between). [build] must be re-runnable
     * against a fresh envelope and re-verify any secret it relies on.
     */
    private suspend fun rotate(
        vaultId: String,
        build: suspend (KeyEnvelopeDto) -> KeyEnvelopeDto
    ): KeyEnvelopeDto {
        var attempt = 0
        while (true) {
            val current = fetchChecked(vaultId)
            val next = build(current)
            try {
                val stored = api.putKeyEnvelope(vaultId, current.keyVersion, next)
                pins.pinKeyVersion(vaultId, stored.keyVersion)
                return stored
            } catch (e: ApiException) {
                if (e.status == 409 && attempt == 0) {
                    attempt++
                    continue
                }
                if (e.isKeyEnvelopeRotationUnsupported()) {
                    throw AppErrorException(
                        KeyEnvelopeWarnings.UPGRADE_UNSUPPORTED
                    )
                }
                throw e
            }
        }
    }

    private suspend fun fetchChecked(vaultId: String): KeyEnvelopeDto {
        val envelope = api.getKeyEnvelope(vaultId)
        E2eeEngine.validateKeyEnvelope(envelope)
        checkPin(vaultId, envelope)
        pins.pinKeyVersion(vaultId, envelope.keyVersion)
        return envelope
    }

    private suspend fun checkPin(vaultId: String, envelope: KeyEnvelopeDto) {
        val pinned = pins.pinnedKeyVersion(vaultId)
        if (pinned != null && envelope.keyVersion < pinned) {
            throw AppErrorException("err_key_envelope_rollback")
        }
    }

    /** userId is only needed to verify AAD at key_version >= 2. */
    private fun requireUserIdFor(envelope: KeyEnvelopeDto): String? {
        if (envelope.keyVersion == E2eeEngine.LEGACY_KEY_VERSION) {
            return userIdProvider()
        }
        return requireUserId()
    }

    private fun requireUserId(): String =
        userIdProvider()?.takeIf { it.isNotEmpty() }
            ?: throw AppErrorException("err_user_id_missing")
}
