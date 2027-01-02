package com.rsync.shared

import com.ionspin.kotlin.crypto.aead.AuthenticatedEncryptionWithAssociatedData
import com.rsync.shared.crypto.Base64Url
import com.rsync.shared.crypto.CryptoException
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.RecoveryKey
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CryptoRecoveryTest {

    @Test
    fun recoveryKeyEncodeDecodeRoundTrip() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val generated = RecoveryKey.generate()
        // 56 Base32 chars grouped by 4 with hyphens.
        assertTrue(
            Regex("^([A-Z2-7]{4}-){13}[A-Z2-7]{4}$").matches(generated.display),
            generated.display
        )
        assertContentEquals(generated.rawKey, RecoveryKey.decode(generated.display))
        // Deterministic re-encode.
        assertEquals(generated.display, RecoveryKey.encode(generated.rawKey))
        generated.rawKey.fill(0)
    }

    @Test
    fun recoveryKeyDecodeToleratesCaseSeparatorsAndConfusables() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        // Find a key whose encoding contains both O and I so the 0->O and
        // 1->I transcription tolerance is actually exercised.
        var raw = ByteArray(32)
        var display = RecoveryKey.encode(raw)
        var seed = 0
        while (!display.contains('O') || !display.contains('I')) {
            seed++
            raw = ByteArray(32) { (it * 31 + seed * 17).toByte() }
            display = RecoveryKey.encode(raw)
        }
        assertContentEquals(raw, RecoveryKey.decode(display.lowercase()))
        assertContentEquals(raw, RecoveryKey.decode(display.replace("-", "")))
        assertContentEquals(raw, RecoveryKey.decode(display.replace("-", "  ")))
        assertContentEquals(
            raw,
            RecoveryKey.decode(display.replace('O', '0').replace('I', '1'))
        )
        assertContentEquals(raw, RecoveryKey.decode("  $display\n"))
    }

    @Test
    fun recoveryKeyDecodeRejectsTampering() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val generated = RecoveryKey.generate()
        val flat = generated.display.replace("-", "")
        // Flip one payload character: checksum must catch it.
        val flipped = flat.replaceRange(10, 11, if (flat[10] == 'A') "B" else "A")
        assertFailsWith<CryptoException> { RecoveryKey.decode(flipped) }
        // Wrong length, invalid characters, empty input.
        assertFailsWith<CryptoException> { RecoveryKey.decode(flat.dropLast(1)) }
        assertFailsWith<CryptoException> { RecoveryKey.decode(flat + "A") }
        assertFailsWith<CryptoException> { RecoveryKey.decode(flat.replaceRange(0, 1, "8")) }
        assertFailsWith<CryptoException> { RecoveryKey.decode("") }
        assertFailsWith<CryptoException> { RecoveryKey.decode("not a recovery key") }
        generated.rawKey.fill(0)
    }

    @Test
    @OptIn(ExperimentalUnsignedTypes::class)
    fun aadV2WireFormatMatchesProtocol() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val vaultKey = E2eeEngine.generateVaultKey()
        val envelope = E2eeEngine.createKeyEnvelope(
            "passphrase-123", vaultKey, vaultId = "vlt_aaa", userId = "usr_111"
        )
        // Manually construct the protocol section 1.3 AAD and decrypt with
        // raw libsodium, pinning the exact wire format independent of the
        // engine's own AAD builder.
        val aad = "sync.v1.vault-key-wrap:".encodeToByteArray() +
            "vlt_aaa".encodeToByteArray() + byteArrayOf(0) +
            "usr_111".encodeToByteArray() + byteArrayOf(0) +
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 2) // uint64_be(2)
        val masterKey = E2eeEngine.deriveMasterKey(
            "passphrase-123",
            Base64Url.decode(envelope.kdfSalt),
            envelope.kdfParams
        )
        val opened = try {
            AuthenticatedEncryptionWithAssociatedData.xChaCha20Poly1305IetfDecrypt(
                Base64Url.decode(envelope.wrappedVaultKey).toUByteArray(),
                aad.toUByteArray(),
                Base64Url.decode(envelope.wrapNonce).toUByteArray(),
                masterKey.toUByteArray()
            ).toByteArray()
        } finally {
            masterKey.fill(0)
        }
        assertContentEquals(vaultKey, opened)
    }

    @Test
    fun recoveryWrapRoundTripAndTransplantDetection() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val vaultKey = E2eeEngine.generateVaultKey()
        val recovery = RecoveryKey.generate()
        val envelope = E2eeEngine.createKeyEnvelope(
            "passphrase-123", vaultKey,
            vaultId = "vlt_aaa", userId = "usr_111",
            recoveryRawKey = recovery.rawKey
        )
        assertTrue(envelope.hasRecoveryEnvelope)
        assertEquals(48, Base64Url.decode(envelope.recoveryWrappedVaultKey!!).size)
        assertEquals(24, Base64Url.decode(envelope.recoveryWrapNonce!!).size)

        val opened = E2eeEngine.unlockVaultKeyWithRecoveryKey(
            recovery.rawKey, envelope, vaultId = "vlt_aaa", userId = "usr_111"
        )
        assertContentEquals(vaultKey, opened.vaultKey)
        assertEquals(2, opened.matchedKeyVersion)

        // Wrong recovery key, transplanted vault, transplanted user.
        val other = RecoveryKey.generate()
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKeyWithRecoveryKey(
                other.rawKey, envelope, vaultId = "vlt_aaa", userId = "usr_111"
            )
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKeyWithRecoveryKey(
                recovery.rawKey, envelope, vaultId = "vlt_bbb", userId = "usr_111"
            )
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKeyWithRecoveryKey(
                recovery.rawKey, envelope, vaultId = "vlt_aaa", userId = "usr_222"
            )
        }
        recovery.rawKey.fill(0)
        other.rawKey.fill(0)
    }

    @Test
    fun carriedRecoveryWrapStillOpensAfterRotation() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val vaultKey = E2eeEngine.generateVaultKey()
        val recovery = RecoveryKey.generate()
        // v1 envelope (empty AAD on both wraps), as submitted at creation.
        val v1 = E2eeEngine.createKeyEnvelope(
            "passphrase-123", vaultKey, recoveryRawKey = recovery.rawKey
        )
        assertEquals(1, v1.keyVersion)
        // Auto-upgrade to v2: fresh passphrase wrap, recovery carried verbatim.
        val v2 = E2eeEngine.buildKeyEnvelope(
            passphrase = "passphrase-123",
            vaultKey = vaultKey,
            keyVersion = 2,
            vaultId = "vlt_aaa",
            userId = "usr_111",
            carryRecoveryFrom = v1
        )
        assertEquals(v1.recoveryWrappedVaultKey, v2.recoveryWrappedVaultKey)
        val opened = E2eeEngine.unlockVaultKeyWithRecoveryKey(
            recovery.rawKey, v2, vaultId = "vlt_aaa", userId = "usr_111"
        )
        assertContentEquals(vaultKey, opened.vaultKey)
        assertEquals(null, opened.matchedKeyVersion) // empty-AAD v1 wrap
        assertTrue(opened.needsRewrap)

        // Passphrase change to v3 carries the same recovery wrap again.
        val v3 = E2eeEngine.buildKeyEnvelope(
            passphrase = "new-passphrase-456",
            vaultKey = vaultKey,
            keyVersion = 3,
            vaultId = "vlt_aaa",
            userId = "usr_111",
            carryRecoveryFrom = v2
        )
        assertContentEquals(
            vaultKey,
            E2eeEngine.unlockVaultKeyWithRecoveryKey(
                recovery.rawKey, v3, vaultId = "vlt_aaa", userId = "usr_111"
            ).vaultKey
        )
        assertContentEquals(
            vaultKey,
            E2eeEngine.unlockVaultKey("new-passphrase-456", v3, "vlt_aaa", "usr_111")
        )
        recovery.rawKey.fill(0)
    }

    @Test
    fun keyEnvelopeWireJsonMatchesProtocol() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val vaultKey = E2eeEngine.generateVaultKey()
        val recovery = RecoveryKey.generate()
        val envelope = E2eeEngine.createKeyEnvelope(
            "passphrase-123", vaultKey,
            vaultId = "vlt_aaa", userId = "usr_111",
            recoveryRawKey = recovery.rawKey
        )
        val json = com.rsync.shared.apiJson.encodeToString(
            com.rsync.shared.protocol.UpdateKeyEnvelopeRequest(1, envelope)
        )
        val allowClearJson = com.rsync.shared.apiJson.encodeToString(
            com.rsync.shared.protocol.UpdateKeyEnvelopeRequest(1, envelope, allowClearRecovery = true)
        )
        assertTrue(allowClearJson.contains("\"allow_clear_recovery\":true"), "allow_clear_recovery missing in $allowClearJson")
        // snake_case field names exactly as the server expects.
        for (field in listOf(
            "\"expected_key_version\":1",
            "\"key_envelope\"",
            "\"kdf_algorithm\":\"argon2id\"",
            "\"kdf_salt\"",
            "\"kdf_params\"",
            "\"m_kib\":65536",
            "\"wrapped_vault_key\"",
            "\"wrap_nonce\"",
            "\"key_version\":2",
            "\"recovery_wrapped_vault_key\"",
            "\"recovery_wrap_nonce\""
        )) {
            assertTrue(json.contains(field), "$field missing in $json")
        }
        // Without a recovery envelope the fields are omitted entirely
        // (explicitNulls=false), matching the server's optional fields.
        val bare = com.rsync.shared.apiJson.encodeToString(
            envelope.copy(recoveryWrappedVaultKey = null, recoveryWrapNonce = null)
        )
        assertTrue(!bare.contains("recovery_"), bare)
        // And a server response without recovery fields decodes to nulls.
        val decoded = com.rsync.shared.apiJson.decodeFromString(
            com.rsync.shared.crypto.KeyEnvelopeDto.serializer(), bare
        )
        assertEquals(null, decoded.recoveryWrappedVaultKey)
        recovery.rawKey.fill(0)
    }

    @Test
    fun v1EnvelopeStillUnlocksWithoutIds() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val vaultKey = E2eeEngine.generateVaultKey()
        val v1 = E2eeEngine.createKeyEnvelope("passphrase-123", vaultKey)
        assertEquals(1, v1.keyVersion)
        val opened = E2eeEngine.unlockVaultKeyDetailed("passphrase-123", v1)
        assertContentEquals(vaultKey, opened.vaultKey)
        assertTrue(opened.needsRewrap) // v1 should auto-upgrade on unlock
    }
}
