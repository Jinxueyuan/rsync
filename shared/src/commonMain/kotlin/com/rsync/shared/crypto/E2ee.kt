package com.rsync.shared.crypto

import com.rsync.shared.normalizeNfc
import com.ionspin.kotlin.crypto.LibsodiumInitializer
import com.ionspin.kotlin.crypto.aead.AuthenticatedEncryptionWithAssociatedData
import com.ionspin.kotlin.crypto.util.LibsodiumRandom
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class KdfParamsDto(
    @SerialName("m_kib") val mKib: Int = 65536,
    val t: Int = 3,
    val p: Int = 1
)

@Serializable
data class KeyEnvelopeDto(
    @SerialName("kdf_algorithm") val kdfAlgorithm: String = "argon2id",
    @SerialName("kdf_salt") val kdfSalt: String,
    @SerialName("kdf_params") val kdfParams: KdfParamsDto = KdfParamsDto(),
    @SerialName("wrapped_vault_key") val wrappedVaultKey: String,
    @SerialName("wrap_nonce") val wrapNonce: String,
    @SerialName("key_version") val keyVersion: Int = 1
)

@Serializable
data class EncryptedMetaPlain(
    @SerialName("client_mtime_ms") val clientMtimeMs: Long,
    @SerialName("plain_size_bytes") val plainSizeBytes: Long,
    @SerialName("chunk_plain_hashes") val chunkPlainHashes: List<String>
)

data class VaultSubkeys(
    val contentKey: ByteArray,
    val pathKey: ByteArray,
    val pathMacKey: ByteArray
)

data class EncryptedChunk(
    val wire: ByteArray,
    val ciphertextSha256: String,
    val plainSha256: String
)

class CryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

object E2eeEngine {
    const val CHUNK_SIZE = 2 * 1024 * 1024
    private const val WIRE_VERSION: Byte = 0x01
    private const val NONCE_BYTES = 24
    private const val TAG_BYTES = 16

    private var initialized = false
    private val initMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun ensureInitialized() {
        if (initialized && LibsodiumInitializer.isInitialized()) return
        initMutex.withLock {
            if (!initialized || !LibsodiumInitializer.isInitialized()) {
                // LibsodiumInitializer.initialize() is idempotent.
                LibsodiumInitializer.initialize()
                initialized = true
            }
        }
    }

    fun randomBytes(size: Int): ByteArray = LibsodiumRandom.buf(size).toByteArray()

    fun generateVaultKey(): ByteArray = randomBytes(32)

    /** Generates a 256-bit recovery key formatted as grouped Base32 for offline backup. */
    fun generateRecoveryKey(): String {
        val bytes = randomBytes(32)
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var buffer = 0
        var bits = 0
        val sb = StringBuilder()
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(alphabet[(buffer ushr bits) and 31])
            }
        }
        val raw = sb.toString()
        return raw.chunked(8).joinToString("-")
    }

    fun createKeyEnvelope(passphrase: String, vaultKey: ByteArray): KeyEnvelopeDto {
        require(vaultKey.size == 32) { "VaultKey must be 32 bytes" }
        val params = KdfParamsDto()
        val salt = randomBytes(32)
        val masterKey = deriveMasterKey(passphrase, salt, params)
        val nonce = randomBytes(NONCE_BYTES)
        val wrapped = xchachaEncrypt(vaultKey, ByteArray(0), nonce, masterKey)
        return KeyEnvelopeDto(
            kdfSalt = Base64Url.encode(salt),
            kdfParams = params,
            wrappedVaultKey = Base64Url.encode(wrapped),
            wrapNonce = Base64Url.encode(nonce),
            keyVersion = 1
        )
    }

    fun unlockVaultKey(passphrase: String, envelope: KeyEnvelopeDto): ByteArray {
        if (envelope.kdfAlgorithm != "argon2id") throw CryptoException("unsupported KDF algorithm")
        val salt = Base64Url.decode(envelope.kdfSalt)
        if (salt.size != 32) throw CryptoException("invalid kdf_salt length")
        val params = envelope.kdfParams
        val masterKey = deriveMasterKey(passphrase, salt, params)
        val nonce = Base64Url.decode(envelope.wrapNonce)
        if (nonce.size != NONCE_BYTES) throw CryptoException("invalid wrap_nonce length")
        val wrapped = Base64Url.decode(envelope.wrappedVaultKey)
        return try {
            val key = xchachaDecrypt(wrapped, ByteArray(0), nonce, masterKey)
            if (key.size != 32) throw CryptoException("invalid vault key length")
            key
        } catch (e: CryptoException) {
            throw e
        } catch (e: Exception) {
            throw CryptoException("incorrect passphrase or corrupted key envelope", e)
        }
    }

    fun deriveMasterKey(passphrase: String, salt: ByteArray, params: KdfParamsDto): ByteArray {
        return Argon2id.hash(
            password = passphrase.encodeToByteArray(),
            salt = salt,
            memoryKib = params.mKib,
            iterations = params.t,
            parallelism = params.p,
            outputLength = 32
        )
    }

    fun deriveSubkeys(vaultKey: ByteArray): VaultSubkeys {
        return VaultSubkeys(
            contentKey = Digest.hkdfExpand(vaultKey, "sync.v1.content".encodeToByteArray(), 32),
            pathKey = Digest.hkdfExpand(vaultKey, "sync.v1.path".encodeToByteArray(), 32),
            pathMacKey = Digest.hkdfExpand(vaultKey, "sync.v1.path_mac".encodeToByteArray(), 32)
        )
    }

    fun normalizePath(rawPath: String): String {
        val unified = rawPath.replace('\\', '/').trim('/')
        if (unified.isEmpty()) throw CryptoException("empty path")
        val segments = unified.split('/')
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == ".." || segment.contains('\u0000')) {
                throw CryptoException("invalid path segment")
            }
        }
        return segments.joinToString("/") { normalizeNfc(it) }
    }

    fun pathHash(pathMacKey: ByteArray, normalizedPath: String): String {
        val normalized = normalizePath(normalizedPath)
        return Digest.hmacSha256Hex(pathMacKey, normalized.encodeToByteArray())
    }

    private fun pathAad(vaultId: String, fileId: String): ByteArray =
        "sync.v1.path:".encodeToByteArray() + vaultId.encodeToByteArray() +
            byteArrayOf(0) + fileId.encodeToByteArray()

    private fun metaAad(vaultId: String, fileId: String): ByteArray =
        "sync.v1.meta:".encodeToByteArray() + vaultId.encodeToByteArray() +
            byteArrayOf(0) + fileId.encodeToByteArray()

    private fun chunkAad(vaultId: String, fileId: String, chunkIndex: Int): ByteArray {
        val prefix = "sync.v1.chunk:".encodeToByteArray() + vaultId.encodeToByteArray() +
            byteArrayOf(0) + fileId.encodeToByteArray() + byteArrayOf(0)
        val out = ByteArray(prefix.size + 4)
        prefix.copyInto(out, 0)
        out[prefix.size] = ((chunkIndex ushr 24) and 0xff).toByte()
        out[prefix.size + 1] = ((chunkIndex ushr 16) and 0xff).toByte()
        out[prefix.size + 2] = ((chunkIndex ushr 8) and 0xff).toByte()
        out[prefix.size + 3] = (chunkIndex and 0xff).toByte()
        return out
    }

    fun encryptPath(pathKey: ByteArray, vaultId: String, fileId: String, normalizedPath: String): String {
        val nonce = randomBytes(NONCE_BYTES)
        val plaintext = normalizePath(normalizedPath).encodeToByteArray()
        val ciphertext = xchachaEncrypt(plaintext, pathAad(vaultId, fileId), nonce, pathKey)
        return Base64Url.encode(wireEnvelope(nonce, ciphertext))
    }

    fun decryptPath(pathKey: ByteArray, vaultId: String, fileId: String, encryptedPath: String): String {
        val (nonce, ciphertext) = parseWireEnvelope(Base64Url.decode(encryptedPath))
        val plain = xchachaDecrypt(ciphertext, pathAad(vaultId, fileId), nonce, pathKey)
        return normalizePath(plain.decodeToString())
    }

    fun encryptMeta(pathKey: ByteArray, vaultId: String, fileId: String, meta: EncryptedMetaPlain): String {
        val nonce = randomBytes(NONCE_BYTES)
        val plaintext = Json { encodeDefaults = true }.encodeToString(EncryptedMetaPlain.serializer(), meta).encodeToByteArray()
        val ciphertext = xchachaEncrypt(plaintext, metaAad(vaultId, fileId), nonce, pathKey)
        return Base64Url.encode(wireEnvelope(nonce, ciphertext))
    }

    fun decryptMeta(pathKey: ByteArray, vaultId: String, fileId: String, encryptedMeta: String): EncryptedMetaPlain {
        val (nonce, ciphertext) = parseWireEnvelope(Base64Url.decode(encryptedMeta))
        val plain = xchachaDecrypt(ciphertext, metaAad(vaultId, fileId), nonce, pathKey)
        return Json { ignoreUnknownKeys = true }.decodeFromString(EncryptedMetaPlain.serializer(), plain.decodeToString())
    }

    fun encryptChunk(
        contentKey: ByteArray,
        vaultId: String,
        fileId: String,
        chunkIndex: Int,
        plaintext: ByteArray
    ): EncryptedChunk {
        val nonce = randomBytes(NONCE_BYTES)
        val ciphertext = xchachaEncrypt(plaintext, chunkAad(vaultId, fileId, chunkIndex), nonce, contentKey)
        val wire = wireEnvelope(nonce, ciphertext)
        return EncryptedChunk(
            wire = wire,
            ciphertextSha256 = Digest.sha256Hex(wire),
            plainSha256 = Digest.sha256Hex(plaintext)
        )
    }

    fun decryptChunk(
        contentKey: ByteArray,
        vaultId: String,
        fileId: String,
        chunkIndex: Int,
        wire: ByteArray
    ): ByteArray {
        val (nonce, ciphertext) = parseWireEnvelope(wire)
        return xchachaDecrypt(ciphertext, chunkAad(vaultId, fileId, chunkIndex), nonce, contentKey)
    }

    private fun wireEnvelope(nonce: ByteArray, ciphertextAndTag: ByteArray): ByteArray {
        val out = ByteArray(1 + nonce.size + ciphertextAndTag.size)
        out[0] = WIRE_VERSION
        nonce.copyInto(out, 1)
        ciphertextAndTag.copyInto(out, 1 + nonce.size)
        return out
    }

    private fun parseWireEnvelope(wire: ByteArray): Pair<ByteArray, ByteArray> {
        if (wire.size < 1 + NONCE_BYTES + TAG_BYTES || wire[0] != WIRE_VERSION) {
            throw CryptoException("invalid ciphertext wire format")
        }
        val nonce = wire.copyOfRange(1, 1 + NONCE_BYTES)
        val ciphertext = wire.copyOfRange(1 + NONCE_BYTES, wire.size)
        return nonce to ciphertext
    }

    private fun xchachaEncrypt(plaintext: ByteArray, aad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        val result = AuthenticatedEncryptionWithAssociatedData.xChaCha20Poly1305IetfEncrypt(
            plaintext.toUByteArray(),
            aad.toUByteArray(),
            nonce.toUByteArray(),
            key.toUByteArray()
        )
        return result.toByteArray()
    }

    private fun xchachaDecrypt(ciphertextAndTag: ByteArray, aad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        return AuthenticatedEncryptionWithAssociatedData.xChaCha20Poly1305IetfDecrypt(
            ciphertextAndTag.toUByteArray(),
            aad.toUByteArray(),
            nonce.toUByteArray(),
            key.toUByteArray()
        ).toByteArray()
    }
    private fun baseAad(vaultId: String, fileId: String): ByteArray =
        "sync.v1.base:".encodeToByteArray() + vaultId.encodeToByteArray() +
            byteArrayOf(0) + fileId.encodeToByteArray()

    /** Encrypts a local plaintext ancestor snapshot for three-way merge (stored in Room). */
    fun encryptBaseSnapshot(contentKey: ByteArray, vaultId: String, fileId: String, plaintext: ByteArray): ByteArray {
        val nonce = randomBytes(NONCE_BYTES)
        val ciphertext = xchachaEncrypt(plaintext, baseAad(vaultId, fileId), nonce, contentKey)
        return wireEnvelope(nonce, ciphertext)
    }

    fun decryptBaseSnapshot(contentKey: ByteArray, vaultId: String, fileId: String, wire: ByteArray): ByteArray {
        val (nonce, ciphertext) = parseWireEnvelope(wire)
        return xchachaDecrypt(ciphertext, baseAad(vaultId, fileId), nonce, contentKey)
    }
}
