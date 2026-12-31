package com.rsync.shared.crypto

import com.rsync.shared.normalizeNfc
import com.rsync.shared.normalizeNfd
import com.ionspin.kotlin.crypto.LibsodiumInitializer
import com.ionspin.kotlin.crypto.aead.AuthenticatedEncryptionWithAssociatedData
import com.ionspin.kotlin.crypto.util.LibsodiumRandom
import kotlin.concurrent.Volatile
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
) {
    // wrappedVaultKey/kdfSalt are not plaintext secrets, but keep them out
    // of logs anyway: together with a weak passphrase they are offline-
    // guessing material.
    override fun toString(): String =
        "KeyEnvelopeDto(kdfAlgorithm=$kdfAlgorithm, kdfSalt=***, kdfParams=$kdfParams, " +
            "wrappedVaultKey=***, wrapNonce=***, keyVersion=$keyVersion)"
}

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
) {
    override fun toString(): String = "VaultSubkeys(***)"

    /** Zeroes all subkeys. Call when the owning engine stops / locks. */
    fun wipe() {
        contentKey.fill(0)
        pathKey.fill(0)
        pathMacKey.fill(0)
    }
}

data class EncryptedChunk(
    val wire: ByteArray,
    val ciphertextSha256: String,
    val plainSha256: String
) {
    override fun toString(): String =
        "EncryptedChunk(wire=${wire.size} bytes, ciphertextSha256=$ciphertextSha256, plainSha256=$plainSha256)"
}

class CryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

object E2eeEngine {
    const val CHUNK_SIZE = 2 * 1024 * 1024
    private const val WIRE_VERSION: Byte = 0x01
    private const val NONCE_BYTES = 24
    private const val TAG_BYTES = 16

    // Accepted KDF parameter range at unlock time. The envelope comes from
    // the server and is untrusted: without bounds a hostile/buggy envelope
    // could OOM (m) or hang (t) every device that tries to unlock.
    // Defaults for new envelopes are m=64 MiB, t=3, p=1; the range leaves
    // room to raise parameters later (up to 1 GiB / t=10 / p=16) while
    // rejecting anything weaker than 16 MiB (downgrade) or absurd.
    // Note the server currently only stores m in 8 MiB..1 GiB, t 1..10,
    // p 1..8, so in-range-but-server-rejected values cannot be persisted
    // through the current API anyway.
    const val MIN_KDF_MEMORY_KIB = 16 * 1024
    const val MAX_KDF_MEMORY_KIB = 1024 * 1024
    const val MIN_KDF_ITERATIONS = 1
    const val MAX_KDF_ITERATIONS = 10
    const val MIN_KDF_PARALLELISM = 1
    const val MAX_KDF_PARALLELISM = 16

    /** key_version 1: empty AAD (legacy). 2: AAD binds vaultId + KDF params. */
    const val LEGACY_KEY_VERSION = 1
    const val AAD_KEY_VERSION = 2

    // Bounds for server-supplied encrypted fields, checked before decoding
    // so a hostile response cannot force a huge allocation. Generous vs.
    // real values: a path is at most a few KiB; meta holds one 64-char
    // hash per 2 MiB chunk (~67 bytes JSON each), so 16 MiB of base64
    // covers a single file of well over 100 GiB.
    private const val MAX_ENCRYPTED_PATH_CHARS = 1024 * 1024
    private const val MAX_ENCRYPTED_META_CHARS = 16 * 1024 * 1024

    // Written under initMutex, read lock-free from arbitrary threads at
    // every libsodium entry point, hence @Volatile.
    @Volatile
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

    /**
     * Fail-fast guard for libsodium entry points. Callers must await
     * [ensureInitialized] first (it is suspending; these entry points are
     * not). Without the check a missed init surfaces as an opaque native
     * crash/UnsatisfiedLinkError deep inside the bindings instead of a
     * diagnosable [CryptoException] at the call site.
     */
    private fun requireInitialized() {
        if (!initialized) {
            // Libsodium may have been initialized outside this object.
            if (LibsodiumInitializer.isInitialized()) {
                initialized = true
            } else {
                throw CryptoException(
                    "E2eeEngine not initialized; call ensureInitialized() first"
                )
            }
        }
    }

    fun randomBytes(size: Int): ByteArray {
        requireInitialized()
        return LibsodiumRandom.buf(size).toByteArray()
    }

    fun generateVaultKey(): ByteArray = randomBytes(32)

    /**
     * Creates a key envelope. The passphrase is NFC-normalized first, so
     * the same passphrase typed in composed or decomposed form derives the
     * same master key on every platform.
     *
     * With [vaultId] the envelope is key_version 2 and the wrap AAD binds
     * the vaultId (plus KDF algorithm/params/salt), so an envelope cannot
     * be transplanted to another vault. Without it the legacy v1 format
     * (empty AAD) is produced: the server assigns the vaultId at creation
     * time and currently has no endpoint to replace an envelope, so new
     * vaults must stay v1 until the server supports rewrap-on-unlock
     * (see unlockVaultKey). Do not switch the default before then, and
     * note older clients cannot unlock v2 envelopes.
     */
    fun createKeyEnvelope(passphrase: String, vaultKey: ByteArray, vaultId: String? = null): KeyEnvelopeDto {
        require(vaultKey.size == 32) { "VaultKey must be 32 bytes" }
        require(vaultId == null || vaultId.isNotEmpty()) { "vaultId must not be empty" }
        val params = KdfParamsDto()
        val salt = randomBytes(32)
        val nonce = randomBytes(NONCE_BYTES)
        val keyVersion = if (vaultId != null) AAD_KEY_VERSION else LEGACY_KEY_VERSION
        val aad = if (vaultId != null) {
            keyEnvelopeAad(vaultId, "argon2id", params, salt, keyVersion)
        } else {
            ByteArray(0)
        }
        val masterKey = deriveMasterKey(normalizeNfc(passphrase), salt, params)
        try {
            val wrapped = xchachaEncrypt(vaultKey, aad, nonce, masterKey)
            return KeyEnvelopeDto(
                kdfSalt = Base64Url.encode(salt),
                kdfParams = params,
                wrappedVaultKey = Base64Url.encode(wrapped),
                wrapNonce = Base64Url.encode(nonce),
                keyVersion = keyVersion
            )
        } finally {
            masterKey.fill(0)
        }
    }

    /**
     * Unlocks [envelope]. [vaultId] is required for key_version 2
     * envelopes (AAD check) and ignored for legacy v1 envelopes, so
     * callers should always pass the vault they asked the server for.
     *
     * Passphrase compatibility: new envelopes are created from the
     * NFC-normalized passphrase. Legacy envelopes were created from the
     * passphrase exactly as typed, which may have been decomposed (NFD)
     * on some platforms. So try NFC first, then the raw input, then the
     * NFD form (covers typing NFC against a legacy envelope that was
     * created from NFD input). Extra Argon2 runs only happen when the
     * earlier candidates fail and the forms actually differ.
     */
    fun unlockVaultKey(passphrase: String, envelope: KeyEnvelopeDto, vaultId: String? = null): ByteArray {
        validateKeyEnvelope(envelope)
        val salt = decodeEnvelopeField(envelope.kdfSalt, "kdf_salt")
        if (salt.size != 32) throw CryptoException("invalid kdf_salt length")
        val nonce = decodeEnvelopeField(envelope.wrapNonce, "wrap_nonce")
        if (nonce.size != NONCE_BYTES) throw CryptoException("invalid wrap_nonce length")
        val wrapped = decodeEnvelopeField(envelope.wrappedVaultKey, "wrapped_vault_key")
        if (wrapped.size != 32 + TAG_BYTES) throw CryptoException("invalid wrapped_vault_key length")
        val aad = when (envelope.keyVersion) {
            LEGACY_KEY_VERSION -> ByteArray(0)
            AAD_KEY_VERSION -> {
                val id = vaultId?.takeIf { it.isNotEmpty() }
                    ?: throw CryptoException("key_version 2 envelope requires vaultId to unlock")
                keyEnvelopeAad(id, envelope.kdfAlgorithm, envelope.kdfParams, salt, envelope.keyVersion)
            }
            else -> throw CryptoException("unsupported key_version: ${envelope.keyVersion}")
        }
        val candidates = listOf(normalizeNfc(passphrase), passphrase, normalizeNfd(passphrase)).distinct()
        var lastFailure: Exception? = null
        for (candidate in candidates) {
            val masterKey = deriveMasterKey(candidate, salt, envelope.kdfParams)
            try {
                val key = xchachaDecrypt(wrapped, aad, nonce, masterKey)
                if (key.size != 32) {
                    key.fill(0)
                    throw CryptoException("invalid vault key length")
                }
                return key
            } catch (e: CryptoException) {
                throw e
            } catch (e: Exception) {
                lastFailure = e
            } finally {
                masterKey.fill(0)
            }
        }
        throw CryptoException("incorrect passphrase or corrupted key envelope", lastFailure)
    }

    private fun decodeEnvelopeField(value: String, field: String): ByteArray =
        try {
            Base64Url.decode(value)
        } catch (e: IllegalArgumentException) {
            throw CryptoException("invalid $field encoding", e)
        }

    private fun keyEnvelopeAad(
        vaultId: String,
        kdfAlgorithm: String,
        params: KdfParamsDto,
        salt: ByteArray,
        keyVersion: Int
    ): ByteArray {
        val prefix = "sync.v1.key-envelope:".encodeToByteArray() +
            vaultId.encodeToByteArray() + byteArrayOf(0) +
            kdfAlgorithm.encodeToByteArray() + byteArrayOf(0)
        val out = ByteArray(prefix.size + 16 + salt.size)
        prefix.copyInto(out, 0)
        var pos = prefix.size
        for (value in intArrayOf(keyVersion, params.mKib, params.t, params.p)) {
            out[pos++] = (value and 0xff).toByte()
            out[pos++] = ((value ushr 8) and 0xff).toByte()
            out[pos++] = ((value ushr 16) and 0xff).toByte()
            out[pos++] = ((value ushr 24) and 0xff).toByte()
        }
        salt.copyInto(out, pos)
        return out
    }

    /** Validates untrusted envelope metadata before any KDF work runs. */
    fun validateKeyEnvelope(envelope: KeyEnvelopeDto) {
        if (envelope.kdfAlgorithm != "argon2id") throw CryptoException("unsupported KDF algorithm")
        if (envelope.keyVersion != LEGACY_KEY_VERSION && envelope.keyVersion != AAD_KEY_VERSION) {
            throw CryptoException("unsupported key_version: ${envelope.keyVersion}")
        }
        validateKdfParams(envelope.kdfParams)
    }

    fun validateKdfParams(params: KdfParamsDto) {
        if (params.mKib !in MIN_KDF_MEMORY_KIB..MAX_KDF_MEMORY_KIB ||
            params.t !in MIN_KDF_ITERATIONS..MAX_KDF_ITERATIONS ||
            params.p !in MIN_KDF_PARALLELISM..MAX_KDF_PARALLELISM
        ) {
            throw CryptoException(
                "KDF parameters out of accepted range " +
                    "(m_kib=${params.mKib}, t=${params.t}, p=${params.p})"
            )
        }
    }

    fun deriveMasterKey(passphrase: String, salt: ByteArray, params: KdfParamsDto): ByteArray {
        validateKdfParams(params)
        val passwordBytes = passphrase.encodeToByteArray()
        try {
            return Argon2id.hash(
                password = passwordBytes,
                salt = salt,
                memoryKib = params.mKib,
                iterations = params.t,
                parallelism = params.p,
                outputLength = 32
            )
        } finally {
            passwordBytes.fill(0)
        }
    }

    fun deriveSubkeys(vaultKey: ByteArray): VaultSubkeys {
        require(vaultKey.size == 32) { "VaultKey must be 32 bytes" }
        return VaultSubkeys(
            contentKey = Digest.hkdfExpand(vaultKey, "sync.v1.content".encodeToByteArray(), 32),
            pathKey = Digest.hkdfExpand(vaultKey, "sync.v1.path".encodeToByteArray(), 32),
            pathMacKey = Digest.hkdfExpand(vaultKey, "sync.v1.path_mac".encodeToByteArray(), 32)
        )
    }

    /**
     * Canonical sync path: forward slashes, NFC, no leading/trailing slash.
     *
     * Rejects anything that cannot be materialized identically on every
     * supported platform or that aliases another file on Windows:
     * empty/`.`/`..` segments, control characters (U+0000..U+001F, U+007F),
     * `:` (drive letter / NTFS alternate data stream separator), segments
     * ending in `.` or space (Win32 strips them, so `a.` and `a` would
     * collide), and Windows reserved device names (CON/PRN/AUX/NUL/
     * COM1-9/LPT1-9, with any extension, case-insensitive).
     *
     * Trade-off: a pre-existing file whose name hits these rules (legal on
     * Linux/Android) stops syncing instead of silently aliasing or failing
     * to write on Windows; it must be renamed locally.
     */
    fun normalizePath(rawPath: String): String {
        val unified = rawPath.replace('\\', '/').trim('/')
        if (unified.isEmpty()) throw CryptoException("empty path")
        val segments = unified.split('/')
        return segments.joinToString("/") { segment ->
            val normalized = normalizeNfc(segment)
            if (!isValidPathSegment(normalized)) {
                throw CryptoException("invalid path segment")
            }
            normalized
        }
    }

    private fun isValidPathSegment(segment: String): Boolean {
        if (segment.isEmpty() || segment == "." || segment == "..") return false
        if (segment.endsWith('.') || segment.endsWith(' ')) return false
        for (c in segment) {
            if (c.code < 0x20 || c.code == 0x7f || c == ':') return false
        }
        val baseName = segment.substringBefore('.').uppercase()
        if (baseName in WINDOWS_RESERVED_NAMES) return false
        return true
    }

    private val WINDOWS_RESERVED_NAMES: Set<String> = buildSet {
        addAll(listOf("CON", "PRN", "AUX", "NUL"))
        for (i in 1..9) {
            add("COM$i")
            add("LPT$i")
        }
        // Win32 also reserves the superscript variants COM¹/COM²/COM³, LPT¹...
        for (suffix in listOf("\u00b9", "\u00b2", "\u00b3")) {
            add("COM$suffix")
            add("LPT$suffix")
        }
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
        if (encryptedPath.length > MAX_ENCRYPTED_PATH_CHARS) {
            throw CryptoException("encrypted path too large")
        }
        val (nonce, ciphertext) = parseWireEnvelope(decodeEnvelopeField(encryptedPath, "encrypted_path"))
        val plain = xchachaDecrypt(ciphertext, pathAad(vaultId, fileId), nonce, pathKey)
        try {
            return normalizePath(plain.decodeToString())
        } finally {
            plain.fill(0)
        }
    }

    fun encryptMeta(pathKey: ByteArray, vaultId: String, fileId: String, meta: EncryptedMetaPlain): String {
        val nonce = randomBytes(NONCE_BYTES)
        val plaintext = Json { encodeDefaults = true }.encodeToString(EncryptedMetaPlain.serializer(), meta).encodeToByteArray()
        val ciphertext = xchachaEncrypt(plaintext, metaAad(vaultId, fileId), nonce, pathKey)
        return Base64Url.encode(wireEnvelope(nonce, ciphertext))
    }

    fun decryptMeta(pathKey: ByteArray, vaultId: String, fileId: String, encryptedMeta: String): EncryptedMetaPlain {
        if (encryptedMeta.length > MAX_ENCRYPTED_META_CHARS) {
            throw CryptoException("encrypted meta too large")
        }
        val (nonce, ciphertext) = parseWireEnvelope(decodeEnvelopeField(encryptedMeta, "encrypted_meta"))
        val plain = xchachaDecrypt(ciphertext, metaAad(vaultId, fileId), nonce, pathKey)
        try {
            return Json { ignoreUnknownKeys = true }
                .decodeFromString(EncryptedMetaPlain.serializer(), plain.decodeToString())
        } finally {
            plain.fill(0)
        }
    }

    fun encryptChunk(
        contentKey: ByteArray,
        vaultId: String,
        fileId: String,
        chunkIndex: Int,
        plaintext: ByteArray
    ): EncryptedChunk {
        require(chunkIndex >= 0) { "chunkIndex must be >= 0" }
        require(plaintext.size <= CHUNK_SIZE) { "chunk plaintext exceeds CHUNK_SIZE" }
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
        require(chunkIndex >= 0) { "chunkIndex must be >= 0" }
        // A chunk wire is 1 (version) + 24 (nonce) + plaintext + 16 (tag);
        // anything larger is not a chunk this protocol produced.
        if (wire.size > 1 + NONCE_BYTES + CHUNK_SIZE + TAG_BYTES) {
            throw CryptoException("chunk wire too large")
        }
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

    @OptIn(ExperimentalUnsignedTypes::class)
    private fun xchachaEncrypt(plaintext: ByteArray, aad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        requireInitialized()
        // The libsodium bindings take UByteArray copies; wipe our copies
        // (above all the key) instead of leaving them for the GC. The
        // caller's arrays are never wiped here.
        val plainCopy = plaintext.toUByteArray()
        val aadCopy = aad.toUByteArray()
        val nonceCopy = nonce.toUByteArray()
        val keyCopy = key.toUByteArray()
        try {
            val result = AuthenticatedEncryptionWithAssociatedData.xChaCha20Poly1305IetfEncrypt(
                plainCopy, aadCopy, nonceCopy, keyCopy
            )
            try {
                return result.toByteArray()
            } finally {
                result.fill(0u)
            }
        } finally {
            plainCopy.fill(0u)
            aadCopy.fill(0u)
            nonceCopy.fill(0u)
            keyCopy.fill(0u)
        }
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    private fun xchachaDecrypt(ciphertextAndTag: ByteArray, aad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        requireInitialized()
        val cipherCopy = ciphertextAndTag.toUByteArray()
        val aadCopy = aad.toUByteArray()
        val nonceCopy = nonce.toUByteArray()
        val keyCopy = key.toUByteArray()
        try {
            val result = AuthenticatedEncryptionWithAssociatedData.xChaCha20Poly1305IetfDecrypt(
                cipherCopy, aadCopy, nonceCopy, keyCopy
            )
            try {
                return result.toByteArray()
            } finally {
                result.fill(0u)
            }
        } finally {
            cipherCopy.fill(0u)
            aadCopy.fill(0u)
            nonceCopy.fill(0u)
            keyCopy.fill(0u)
        }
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
