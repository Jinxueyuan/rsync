package com.rsync.shared

import com.rsync.shared.app.AppErrorException
import com.rsync.shared.app.KeyEnvelopeApi
import com.rsync.shared.app.KeyEnvelopeService
import com.rsync.shared.app.KeyEnvelopeWarnings
import com.rsync.shared.app.KeyVersionPinStore
import com.rsync.shared.crypto.CryptoException
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.KeyEnvelopeDto
import com.rsync.shared.network.ApiException
import com.rsync.shared.protocol.VaultDto
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * In-memory fake of the server key-envelope endpoints, mirroring the real
 * semantics: server-assigned vault_id, whole-envelope PUT with CAS on
 * key_version (omitted recovery fields are cleared), 409 on version
 * mismatch. Modes emulate older servers.
 */
private class FakeKeyEnvelopeServer : KeyEnvelopeApi {
    val envelopes = mutableMapOf<String, KeyEnvelopeDto>()
    private var nextId = 0

    /** Old server: unknown recovery fields silently dropped on create. */
    var dropRecoveryOnCreate = false
    /** Old server: recovery fields rejected with 400 on create. */
    var rejectRecoveryOnCreate = false
    /** Old server: PUT key-envelope route missing. */
    var putUnsupported = false
    /** Next PUT answers 409 once (concurrent rotation), then behaves. */
    var conflictOnNextPut = false

    override suspend fun createVault(name: String, envelope: KeyEnvelopeDto): VaultDto {
        if (rejectRecoveryOnCreate && envelope.hasRecoveryEnvelope) {
            throw ApiException(400, "bad_request", "unknown field")
        }
        val id = "vlt_fake${++nextId}"
        envelopes[id] = if (dropRecoveryOnCreate) {
            envelope.copy(recoveryWrappedVaultKey = null, recoveryWrapNonce = null)
        } else {
            envelope
        }
        return VaultDto(id = id, name = name, keyVersion = envelope.keyVersion)
    }

    override suspend fun getKeyEnvelope(vaultId: String): KeyEnvelopeDto =
        envelopes[vaultId] ?: throw ApiException(404, "not_found", "vault not found")

    override suspend fun putKeyEnvelope(
        vaultId: String,
        expectedKeyVersion: Int,
        envelope: KeyEnvelopeDto
    ): KeyEnvelopeDto {
        if (putUnsupported) throw ApiException(405, "method_not_allowed", "no route")
        if (conflictOnNextPut) {
            conflictOnNextPut = false
            throw ApiException(409, "conflict", "key_version has changed")
        }
        val current = envelopes[vaultId]
            ?: throw ApiException(404, "not_found", "vault not found")
        if (current.keyVersion != expectedKeyVersion) {
            throw ApiException(409, "conflict", "key_version has changed")
        }
        require(envelope.keyVersion == expectedKeyVersion + 1)
        // Whole-envelope replace: omitted recovery fields are cleared.
        envelopes[vaultId] = envelope
        return envelope
    }
}

private class MemoryPins : KeyVersionPinStore {
    val pins = mutableMapOf<String, Int>()
    override suspend fun pinnedKeyVersion(vaultId: String): Int? = pins[vaultId]
    override suspend fun pinKeyVersion(vaultId: String, keyVersion: Int) {
        val current = pins[vaultId]
        if (current == null || keyVersion > current) pins[vaultId] = keyVersion
    }
}

class KeyEnvelopeServiceTest {
    private fun service(
        server: FakeKeyEnvelopeServer,
        pins: MemoryPins = MemoryPins()
    ) = KeyEnvelopeService(server, userIdProvider = { "usr_111" }, pins = pins)

    @Test
    fun createVaultEnrollsRecoveryAndUpgradesToV2() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val server = FakeKeyEnvelopeServer()
        val svc = service(server)
        val created = svc.createVault("notes", "passphrase-123")
        assertTrue(created.recoveryEnrolled)
        assertEquals(2, created.keyVersion)
        assertEquals(null, created.warningKey)
        val stored = server.envelopes.getValue(created.vault.id)
        assertEquals(2, stored.keyVersion)
        assertTrue(stored.hasRecoveryEnvelope)

        // Passphrase unlock works at v2 with AAD ids.
        val unlocked = svc.unlockAndUpgrade(created.vault.id, "passphrase-123")
        assertContentEquals(created.vaultKey, unlocked.vaultKey)
        assertEquals(2, unlocked.keyVersion)
        assertEquals(null, unlocked.upgradeWarningKey)
    }

    @Test
    fun recoverWithRecoveryKeyResetsPassphrase() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val server = FakeKeyEnvelopeServer()
        val svc = service(server)
        val created = svc.createVault("notes", "passphrase-123")

        val recovered = svc.recoverWithRecoveryKey(
            created.vault.id,
            created.recoveryKeyDisplay.lowercase(),
            "brand-new-passphrase"
        )
        assertContentEquals(created.vaultKey, recovered.vaultKey)
        assertEquals(3, recovered.keyVersion)

        // Old passphrase no longer opens; new one does; recovery key
        // remains valid after recovery.
        assertFailsWith<CryptoException> {
            svc.unlockAndUpgrade(created.vault.id, "passphrase-123")
        }
        val unlocked = svc.unlockAndUpgrade(created.vault.id, "brand-new-passphrase")
        assertContentEquals(created.vaultKey, unlocked.vaultKey)
        val again = svc.recoverWithRecoveryKey(
            created.vault.id, created.recoveryKeyDisplay, "third-passphrase-789"
        )
        assertContentEquals(created.vaultKey, again.vaultKey)

        // Wrong recovery key (valid checksum, wrong secret) is rejected.
        val other = com.rsync.shared.crypto.RecoveryKey.generate()
        assertFailsWith<CryptoException> {
            svc.recoverWithRecoveryKey(created.vault.id, other.display, "whatever-12345")
        }
        other.rawKey.fill(0)
    }

    @Test
    fun createVaultOnOldServerDroppingRecoveryIsExplicit() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val server = FakeKeyEnvelopeServer().apply { dropRecoveryOnCreate = true }
        val svc = service(server)
        val created = svc.createVault("notes", "passphrase-123")
        // Never silent: enrolled=false + warning, vault still created and
        // upgraded to v2 for the passphrase envelope.
        assertFalse(created.recoveryEnrolled)
        assertEquals(KeyEnvelopeWarnings.RECOVERY_NOT_SUPPORTED, created.warningKey)
        assertEquals(2, created.keyVersion)
        assertFalse(server.envelopes.getValue(created.vault.id).hasRecoveryEnvelope)
        // And recovery indeed does not work there.
        assertFailsWith<AppErrorException> {
            svc.recoverWithRecoveryKey(
                created.vault.id, created.recoveryKeyDisplay, "new-passphrase-1"
            )
        }
    }

    @Test
    fun createVaultOnOldServerRejectingRecoveryRetriesWithout() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val server = FakeKeyEnvelopeServer().apply {
            rejectRecoveryOnCreate = true
            putUnsupported = true
        }
        val svc = service(server)
        val created = svc.createVault("notes", "passphrase-123")
        assertFalse(created.recoveryEnrolled)
        assertEquals(KeyEnvelopeWarnings.RECOVERY_NOT_SUPPORTED, created.warningKey)
        assertEquals(1, created.keyVersion) // PUT unsupported: stays v1
        val unlocked = svc.unlockAndUpgrade(created.vault.id, "passphrase-123")
        assertContentEquals(created.vaultKey, unlocked.vaultKey)
        assertEquals(KeyEnvelopeWarnings.UPGRADE_UNSUPPORTED, unlocked.upgradeWarningKey)
    }

    @Test
    fun unlockAutoUpgradesV1AndFailureDoesNotBlock() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val server = FakeKeyEnvelopeServer().apply { putUnsupported = true }
        val svc = service(server)
        val created = svc.createVault("notes", "passphrase-123")
        assertEquals(1, created.keyVersion)
        assertTrue(created.recoveryEnrolled) // stored, just not AAD-bound yet
        assertEquals(KeyEnvelopeWarnings.UPGRADE_UNSUPPORTED, created.warningKey)

        // Server upgraded meanwhile: next passphrase unlock rotates to v2.
        server.putUnsupported = false
        val unlocked = svc.unlockAndUpgrade(created.vault.id, "passphrase-123")
        assertContentEquals(created.vaultKey, unlocked.vaultKey)
        assertEquals(2, unlocked.keyVersion)
        assertEquals(null, unlocked.upgradeWarningKey)
        assertTrue(server.envelopes.getValue(created.vault.id).hasRecoveryEnvelope)
    }

    @Test
    fun changePassphrasePreservesRecoveryEnvelope() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val server = FakeKeyEnvelopeServer()
        val svc = service(server)
        val created = svc.createVault("notes", "passphrase-123")
        val before = server.envelopes.getValue(created.vault.id)

        server.conflictOnNextPut = true // exercise the CAS retry
        val outcome = svc.changePassphrase(
            created.vault.id, "passphrase-123", "new-passphrase-456"
        )
        assertEquals(3, outcome.keyVersion)
        assertTrue(outcome.hasRecoveryEnvelope)
        val after = server.envelopes.getValue(created.vault.id)
        // Recovery wrap carried verbatim (PUT would clear it if omitted).
        assertEquals(before.recoveryWrappedVaultKey, after.recoveryWrappedVaultKey)
        assertEquals(before.recoveryWrapNonce, after.recoveryWrapNonce)

        assertFailsWith<CryptoException> {
            svc.unlockAndUpgrade(created.vault.id, "passphrase-123")
        }
        val recovered = svc.recoverWithRecoveryKey(
            created.vault.id, created.recoveryKeyDisplay, "reset-passphrase-1"
        )
        assertContentEquals(created.vaultKey, recovered.vaultKey)

        // Wrong old passphrase cannot rotate.
        assertFailsWith<CryptoException> {
            svc.changePassphrase(created.vault.id, "wrong-old-pass", "another-pass-123")
        }
    }

    @Test
    fun enrollRecoveryKeyOnUnlockedVault() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val server = FakeKeyEnvelopeServer().apply { dropRecoveryOnCreate = true }
        val svc = service(server)
        val created = svc.createVault("notes", "passphrase-123")
        assertFalse(created.recoveryEnrolled)

        // v2 vault, unlocked via stored key: enroll without passphrase.
        val enrolled = svc.enrollRecoveryKey(created.vault.id, created.vaultKey)
        assertEquals(3, enrolled.keyVersion)
        assertTrue(server.envelopes.getValue(created.vault.id).hasRecoveryEnvelope)

        // Passphrase still unlocks (carried wrap) and self-heals to v4.
        val unlocked = svc.unlockAndUpgrade(created.vault.id, "passphrase-123")
        assertContentEquals(created.vaultKey, unlocked.vaultKey)
        assertEquals(4, unlocked.keyVersion)

        // The enrolled recovery key works.
        val recovered = svc.recoverWithRecoveryKey(
            created.vault.id, enrolled.recoveryKeyDisplay, "reset-passphrase-2"
        )
        assertContentEquals(created.vaultKey, recovered.vaultKey)
    }

    @Test
    fun enrollOnV1VaultRequiresPassphrase() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val server = FakeKeyEnvelopeServer().apply {
            dropRecoveryOnCreate = true
            putUnsupported = true
        }
        val svc = service(server)
        val created = svc.createVault("notes", "passphrase-123")
        assertEquals(1, created.keyVersion)

        server.putUnsupported = false
        val error = assertFailsWith<AppErrorException> {
            svc.enrollRecoveryKey(created.vault.id, created.vaultKey)
        }
        assertEquals("err_recovery_enroll_needs_passphrase", error.key)

        val enrolled = svc.enrollRecoveryKey(
            created.vault.id, created.vaultKey, passphrase = "passphrase-123"
        )
        assertEquals(2, enrolled.keyVersion)
        val recovered = svc.recoverWithRecoveryKey(
            created.vault.id, enrolled.recoveryKeyDisplay, "reset-passphrase-3"
        )
        assertContentEquals(created.vaultKey, recovered.vaultKey)
    }

    @Test
    fun rollbackToOlderEnvelopeIsRejectedByPin() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val server = FakeKeyEnvelopeServer()
        val pins = MemoryPins()
        val svc = service(server, pins)
        val created = svc.createVault("notes", "passphrase-123")
        val v2 = server.envelopes.getValue(created.vault.id)
        svc.changePassphrase(created.vault.id, "passphrase-123", "new-passphrase-456")

        // Malicious/buggy server replays the v2 envelope (old passphrase).
        server.envelopes[created.vault.id] = v2
        val error = assertFailsWith<AppErrorException> {
            svc.unlockAndUpgrade(created.vault.id, "passphrase-123")
        }
        assertEquals("err_key_envelope_rollback", error.key)
    }
}
