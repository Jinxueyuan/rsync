package com.rsync.shared

import com.rsync.shared.crypto.Argon2id
import com.rsync.shared.crypto.Blake2b
import com.rsync.shared.crypto.Digest
import com.rsync.shared.crypto.E2eeEngine
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CryptoTest {
    @Test
    fun sha256AndBlake2bVectors() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Digest.sha256Hex("abc".encodeToByteArray())
        )
        assertEquals(
            "ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d1" +
                "7d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923",
            Digest.hexLower(Blake2b.hash("abc".encodeToByteArray(), 64))
        )
    }

    @Test
    fun argon2idVectors() {
        val salt = ByteArray(32) { it.toByte() }
        assertEquals(
            "8af46d62904bdbb312b5afff66d4262db02e8a9863c34b940c8b0ad9b0031198",
            Digest.hexLower(Argon2id.hash("password".encodeToByteArray(), salt, 65536, 3, 1, 32))
        )
        val small32 = Argon2id.hash("password".encodeToByteArray(), salt, 32, 2, 1, 32)
        assertEquals("a4fbb03dc067e60c4e12a7c59e55a48cd49c932411b3ac7a7d66264094e2215a", Digest.hexLower(small32))
    }

    @Test
    fun argon2idSmallVector() {
        val salt = ByteArray(32) { it.toByte() }
        val small = Argon2id.hash("password".encodeToByteArray(), salt, 8, 1, 1, 32)
        assertEquals("d47d24b4a189088b2297eee7045b5f164db197763355f81ae3cdf63686b494f6", Digest.hexLower(small))
        val small32 = Argon2id.hash("password".encodeToByteArray(), salt, 32, 2, 1, 32)
        assertEquals("a4fbb03dc067e60c4e12a7c59e55a48cd49c932411b3ac7a7d66264094e2215a", Digest.hexLower(small32))
    }

    @Test
    fun e2eeRoundTrip() = runBlocking {
        E2eeEngine.ensureInitialized()
        val vaultKey = E2eeEngine.generateVaultKey()
        val envelope = E2eeEngine.createKeyEnvelope("correct horse battery staple", vaultKey)
        assertEquals(32, com.rsync.shared.crypto.Base64Url.decode(envelope.kdfSalt).size)
        assertContentEquals(vaultKey, E2eeEngine.unlockVaultKey("correct horse battery staple", envelope))
        assertFailsWith<Exception> {
            E2eeEngine.unlockVaultKey("wrong passphrase", envelope)
        }

        val sub = E2eeEngine.deriveSubkeys(vaultKey)
        val vaultId = "vlt_test"
        val fileId = "fil_test"
        val path = "docs/你好 世界.md"
        val normalized = E2eeEngine.normalizePath(path)
        val encPath = E2eeEngine.encryptPath(sub.pathKey, vaultId, fileId, normalized)
        assertEquals(normalized, E2eeEngine.decryptPath(sub.pathKey, vaultId, fileId, encPath))
        val hash = E2eeEngine.pathHash(sub.pathMacKey, normalized)
        assertEquals(64, hash.length)

        val plain = ByteArray(5000) { (it % 251).toByte() }
        val chunk = E2eeEngine.encryptChunk(sub.contentKey, vaultId, fileId, 0, plain)
        assertEquals(1 + 24 + plain.size + 16, chunk.wire.size)
        assertContentEquals(plain, E2eeEngine.decryptChunk(sub.contentKey, vaultId, fileId, 0, chunk.wire))
        assertFailsWith<Exception> {
            E2eeEngine.decryptChunk(sub.contentKey, vaultId, fileId, 1, chunk.wire)
        }

        val meta = com.rsync.shared.crypto.EncryptedMetaPlain(123456789L, plain.size.toLong(), listOf(chunk.plainSha256))
        val encMeta = E2eeEngine.encryptMeta(sub.pathKey, vaultId, fileId, meta)
        assertEquals(meta, E2eeEngine.decryptMeta(sub.pathKey, vaultId, fileId, encMeta))
    }

    @Test
    fun pathNormalizationRejectsTraversal() {
        assertFailsWith<Exception> { E2eeEngine.normalizePath("../etc/passwd") }
        assertFailsWith<Exception> { E2eeEngine.normalizePath("a//b") }
        assertEquals("a/b/c", E2eeEngine.normalizePath("/a\\b/c/"))
    }

    @Test
    fun threeWayMergeSimple() {
        val base = "line1\nline2\nline3\n"
        val local = "line1\nline2-local\nline3\n"
        val remote = "line1\nline2\nline3-remote\n"
        assertEquals("line1\nline2-local\nline3-remote\n", com.rsync.shared.sync.ThreeWayMerge.merge(base, local, remote))
        assertEquals(null, com.rsync.shared.sync.ThreeWayMerge.merge(base, "line1-local\nline2\nline3\n", "line1-remote\nline2\nline3\n"))
    }
}
