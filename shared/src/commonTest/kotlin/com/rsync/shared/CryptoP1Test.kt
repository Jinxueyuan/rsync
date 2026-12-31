package com.rsync.shared

import com.ionspin.kotlin.crypto.aead.AuthenticatedEncryptionWithAssociatedData
import com.rsync.shared.crypto.Argon2id
import com.rsync.shared.crypto.Base64Url
import com.rsync.shared.crypto.CryptoException
import com.rsync.shared.crypto.Digest
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.KdfParamsDto
import com.rsync.shared.crypto.KeyEnvelopeDto
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CryptoP1Test {

    @Test
    fun kdfParamsRangeEnforced() {
        // Boundaries of the accepted range (defaults are 65536/3/1).
        E2eeEngine.validateKdfParams(KdfParamsDto(mKib = 16 * 1024, t = 1, p = 1))
        E2eeEngine.validateKdfParams(KdfParamsDto(mKib = 1024 * 1024, t = 10, p = 16))
        E2eeEngine.validateKdfParams(KdfParamsDto())
        for (params in listOf(
            KdfParamsDto(mKib = 16 * 1024 - 1),
            KdfParamsDto(mKib = 1024 * 1024 + 1),
            KdfParamsDto(mKib = Int.MAX_VALUE),
            KdfParamsDto(mKib = -1),
            KdfParamsDto(t = 0),
            KdfParamsDto(t = 11),
            KdfParamsDto(p = 0),
            KdfParamsDto(p = 17),
            KdfParamsDto(p = Int.MAX_VALUE)
        )) {
            assertFailsWith<CryptoException>("params=$params") {
                E2eeEngine.validateKdfParams(params)
            }
        }
    }

    @Test
    fun unlockRejectsHostileEnvelopeBeforeKdf() {
        fun envelope(
            params: KdfParamsDto = KdfParamsDto(),
            keyVersion: Int = 1,
            algorithm: String = "argon2id"
        ) = KeyEnvelopeDto(
            kdfAlgorithm = algorithm,
            kdfSalt = Base64Url.encode(ByteArray(32)),
            kdfParams = params,
            wrappedVaultKey = Base64Url.encode(ByteArray(48)),
            wrapNonce = Base64Url.encode(ByteArray(24)),
            keyVersion = keyVersion
        )
        // Each of these must be rejected by validation, not by running an
        // absurd KDF (the test would hang/OOM otherwise).
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey("pw", envelope(params = KdfParamsDto(mKib = 8 * 1024 * 1024)))
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey("pw", envelope(params = KdfParamsDto(t = 1000)))
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey("pw", envelope(params = KdfParamsDto(mKib = 1024)))
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey("pw", envelope(keyVersion = 0))
        }
        // key_version >= 2 is the AAD format; rotations increment it, so
        // only out-of-server-range values are rejected up front.
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey("pw", envelope(keyVersion = 1001))
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey("pw", envelope(algorithm = "scrypt"))
        }
    }

    @Test
    fun argon2idParallelVectorsUnchanged() {
        // Reference values from libargon2 (argon2id_hash_raw); the first
        // also matches the pre-existing CryptoTest vector. p>1 exercises
        // cross-lane references and the reused scratch buffers.
        val salt = ByteArray(32) { it.toByte() }
        assertEquals(
            "60e83d287fa2c6ad0e02c4d531f5d2701c5c5c659cca31de4e1ee48c7cf8269e",
            Digest.hexLower(Argon2id.hash("password".encodeToByteArray(), salt, 1024, 2, 2, 32))
        )
        assertEquals(
            "4bd98f654c8395c561dfe842ab89079266c578060487498b14a6546f0224e672",
            Digest.hexLower(Argon2id.hash("correct horse".encodeToByteArray(), salt, 4096, 3, 4, 32))
        )
        assertEquals(
            "a91f0c7417f199304e0a7fe5c0d548e7e88ae7fdfa0157c70c3ccdca4c617c76",
            Digest.hexLower(Argon2id.hash("password".encodeToByteArray(), salt, 16384, 1, 16, 32))
        )
    }

    @Test
    fun argon2idRejectsOverflowParameters() {
        val salt = ByteArray(32) { it.toByte() }
        assertFailsWith<IllegalArgumentException> {
            Argon2id.hash("password".encodeToByteArray(), salt, Int.MAX_VALUE, 3, 1, 32)
        }
        assertFailsWith<IllegalArgumentException> {
            Argon2id.hash("password".encodeToByteArray(), salt, 65536, 3, Int.MAX_VALUE, 32)
        }
        assertFailsWith<IllegalArgumentException> {
            Argon2id.hash("password".encodeToByteArray(), salt, 65536, Int.MAX_VALUE, 1, 32)
        }
        assertFailsWith<IllegalArgumentException> {
            Argon2id.hash("password".encodeToByteArray(), salt, 65536, 3, 1, Int.MAX_VALUE)
        }
    }

    @Test
    fun base64UrlStrictDecode() {
        assertContentEquals(byteArrayOf(1), Base64Url.decode("AQ"))
        assertContentEquals(byteArrayOf(1, 2), Base64Url.decode("AQI"))
        assertContentEquals(byteArrayOf(1, 2, 3), Base64Url.decode("AQID"))
        // Correct padding remains accepted for compatibility.
        assertContentEquals(byteArrayOf(1), Base64Url.decode("AQ=="))
        assertContentEquals(byteArrayOf(1, 2), Base64Url.decode("AQI="))
        assertContentEquals(ByteArray(0), Base64Url.decode(""))
        for (bad in listOf(
            "AB",        // non-canonical trailing bits
            "AQJ",       // non-canonical trailing bits
            "A",         // length % 4 == 1
            "AQ ID",     // whitespace
            " AQID",     // leading whitespace (previously trimmed)
            "AQID\n",
            "AQ+/",      // standard alphabet
            "AQ=",       // wrong padding
            "AQID=",     // padding after full group
            "AQ===",     // too much padding
            "A=Q="       // padding in the middle
        )) {
            assertFailsWith<IllegalArgumentException>("input=${bad.escape()}") {
                Base64Url.decode(bad)
            }
        }
        // Round-trip of canonical data is unaffected.
        val data = ByteArray(64) { (it * 37 % 256).toByte() }
        assertContentEquals(data, Base64Url.decode(Base64Url.encode(data)))
    }

    private fun String.escape(): String = replace("\n", "\\n")

    @Test
    fun hkdfExpandLengthValidated() {
        val prk = ByteArray(32) { it.toByte() }
        assertEquals(32, Digest.hkdfExpand(prk, "info".encodeToByteArray(), 32).size)
        assertEquals(255 * 32, Digest.hkdfExpand(prk, "info".encodeToByteArray(), 255 * 32).size)
        for (length in listOf(0, -1, 255 * 32 + 1, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException>("length=$length") {
                Digest.hkdfExpand(prk, "info".encodeToByteArray(), length)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            Digest.hkdfExpand(ByteArray(0), "info".encodeToByteArray(), 32)
        }
    }

    @Test
    fun subkeysWipe() {
        val vaultKey = ByteArray(32) { (it + 1).toByte() }
        val subkeys = E2eeEngine.deriveSubkeys(vaultKey)
        assertTrue(subkeys.contentKey.any { it != 0.toByte() })
        subkeys.wipe()
        assertTrue(subkeys.contentKey.all { it == 0.toByte() })
        assertTrue(subkeys.pathKey.all { it == 0.toByte() })
        assertTrue(subkeys.pathMacKey.all { it == 0.toByte() })
        // The caller's vaultKey is not wiped.
        assertTrue(vaultKey.any { it != 0.toByte() })
    }

    @Test
    fun chunkSizeCaps() {
        val key = ByteArray(32)
        assertFailsWith<IllegalArgumentException> {
            E2eeEngine.encryptChunk(key, "vlt_test", "fil_test", 0, ByteArray(E2eeEngine.CHUNK_SIZE + 1))
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.decryptChunk(
                key, "vlt_test", "fil_test", 0,
                ByteArray(1 + 24 + E2eeEngine.CHUNK_SIZE + 16 + 1)
            )
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.decryptPath(key, "vlt_test", "fil_test", "A".repeat(1024 * 1024 + 1))
        }
    }

    @Test
    @OptIn(ExperimentalUnsignedTypes::class)
    fun passphraseNfcAndLegacyFallback() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val nfc = "caf\u00e9-passphrase"       // é as one code point
        val nfd = "cafe\u0301-passphrase"      // e + combining acute
        assertTrue(nfc != nfd)
        val vaultKey = E2eeEngine.generateVaultKey()

        // New envelopes are NFC-based: both typed forms unlock.
        val envelope = E2eeEngine.createKeyEnvelope(nfd, vaultKey)
        assertEquals(1, envelope.keyVersion)
        assertContentEquals(vaultKey, E2eeEngine.unlockVaultKey(nfc, envelope))
        assertContentEquals(vaultKey, E2eeEngine.unlockVaultKey(nfd, envelope))

        // Legacy envelope created from the raw (NFD) passphrase bytes with
        // empty AAD, as pre-NFC clients produced: typing the same NFD form
        // still unlocks via the raw fallback.
        val salt = ByteArray(32) { (it * 3).toByte() }
        val nonce = ByteArray(24) { (it * 5).toByte() }
        val masterKey = E2eeEngine.deriveMasterKey(nfd, salt, KdfParamsDto())
        val wrapped = try {
            AuthenticatedEncryptionWithAssociatedData.xChaCha20Poly1305IetfEncrypt(
                vaultKey.toUByteArray(),
                ByteArray(0).toUByteArray(),
                nonce.toUByteArray(),
                masterKey.toUByteArray()
            ).toByteArray()
        } finally {
            masterKey.fill(0)
        }
        val legacy = KeyEnvelopeDto(
            kdfSalt = Base64Url.encode(salt),
            wrappedVaultKey = Base64Url.encode(wrapped),
            wrapNonce = Base64Url.encode(nonce),
            keyVersion = 1
        )
        assertContentEquals(vaultKey, E2eeEngine.unlockVaultKey(nfd, legacy))
        // Typing the NFC form against that legacy NFD envelope also works
        // via the explicit NFD candidate fallback.
        assertContentEquals(vaultKey, E2eeEngine.unlockVaultKey(nfc, legacy))
    }

    @Test
    fun keyEnvelopeV2AadBindsVaultAndUser() = runBlocking<Unit> {
        E2eeEngine.ensureInitialized()
        val vaultKey = E2eeEngine.generateVaultKey()
        // Protocol section 1.3 AAD: sync.v1.vault-key-wrap: || vault_id ||
        // 0x00 || user_id || 0x00 || uint64_be(key_version).
        val envelope = E2eeEngine.createKeyEnvelope(
            "passphrase-123", vaultKey, vaultId = "vlt_aaa", userId = "usr_111"
        )
        assertEquals(2, envelope.keyVersion)
        assertContentEquals(
            vaultKey,
            E2eeEngine.unlockVaultKey(
                "passphrase-123", envelope, vaultId = "vlt_aaa", userId = "usr_111"
            )
        )
        // Transplanted to another vault or another user, or unlocked
        // without the ids, the v2 envelope must not open.
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey(
                "passphrase-123", envelope, vaultId = "vlt_bbb", userId = "usr_111"
            )
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey(
                "passphrase-123", envelope, vaultId = "vlt_aaa", userId = "usr_222"
            )
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey("passphrase-123", envelope, vaultId = "vlt_aaa")
        }
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey("passphrase-123", envelope)
        }
        // Tampering with KDF params (within the accepted range) derives a
        // different master key and fails AEAD verification.
        val tampered = envelope.copy(kdfParams = envelope.kdfParams.copy(t = 2))
        assertFailsWith<CryptoException> {
            E2eeEngine.unlockVaultKey(
                "passphrase-123", tampered, vaultId = "vlt_aaa", userId = "usr_111"
            )
        }
    }
}
