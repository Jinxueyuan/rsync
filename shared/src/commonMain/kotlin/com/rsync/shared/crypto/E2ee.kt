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
    @SerialName("key_version") val keyVersion: Int = 1,
    /**
     * VaultKey additionally wrapped with the recovery key (48B ciphertext /
     * 24B nonce, base64url). Optional on the wire; both fields or neither.
     * CAUTION: the server's PUT key-envelope replaces the whole envelope —
     * omitting these fields CLEARS the stored recovery envelope. Every
     * rotation must either fresh-wrap them or carry the current values
     * over verbatim (see docs/key-envelope-v2.md).
     */
    @SerialName("recovery_wrapped_vault_key") val recoveryWrappedVaultKey: String? = null,
    @SerialName("recovery_wrap_nonce") val recoveryWrapNonce: String? = null
) {
    val hasRecoveryEnvelope: Boolean
        get() = recoveryWrappedVaultKey != null && recoveryWrapNonce != null

    // wrappedVaultKey/kdfSalt are not plaintext secrets, but keep them out
    // of logs anyway: together with a weak passphrase they are offline-
    // guessing material.
    override fun toString(): String =
        "KeyEnvelopeDto(kdfAlgorithm=$kdfAlgorithm, kdfSalt=***, kdfParams=$kdfParams, " +
            "wrappedVaultKey=***, wrapNonce=***, keyVersion=$keyVersion, " +
            "hasRecoveryEnvelope=$hasRecoveryEnvelope)"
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

    /**
     * key_version 1: empty AAD (legacy, and the transient state of a
     * just-created vault before its first CAS rotation — the server assigns
     * vault_id, so AAD binding is impossible in the create request itself).
     * key_version >= 2: wrap AAD binds vault_id + user_id + key_version
     * exactly as protocol section 1.3 specifies. Every rotation increments
     * key_version by 1 (server-enforced CAS), so versions above 2 are
     * normal after a passphrase change / recovery enrollment.
     */
    const val LEGACY_KEY_VERSION = 1
    const val AAD_KEY_VERSION = 2
    const val MAX_KEY_VERSION = 1000

    // Bounds for server-supplied encrypted fields, checked before decoding
    // so a hostile response cannot force a huge allocation. Generous vs.
    // real values: a path is at most a few KiB; meta holds one 64-char
    // hash per 2 MiB chunk (~67 bytes JSON each), so 16 MiB of base64
    // covers a single file of well over 100 GiB.
    private const val MAX_ENCRYPTED_PATH_CHARS = 1024 * 1024
    private const val MAX_ENCRYPTED_META_CHARS = 16 * 1024 * 1024

    /** Server-enforced `encrypted_meta` length cap on commit (protocol 1.4). */
    const val SERVER_MAX_ENCRYPTED_META_CHARS = 65_536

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

    @OptIn(ExperimentalUnsignedTypes::class)
    fun randomBytes(size: Int): ByteArray {
        requireInitialized()
        return LibsodiumRandom.buf(size).toByteArray()
    }

    fun generateVaultKey(): ByteArray = randomBytes(32)

    /**
     * Protocol section 1.3 wrap AAD:
     * `UTF8(prefix) || UTF8(vault_id) || 0x00 || UTF8(user_id) || 0x00 ||
     * uint64_be(key_version)`. Mandatory for key_version >= 2.
     */
    internal fun vaultKeyWrapAad(vaultId: String, userId: String, keyVersion: Int): ByteArray =
        wrapAad("sync.v1.vault-key-wrap:", vaultId, userId, keyVersion)

    internal fun recoveryKeyWrapAad(vaultId: String, userId: String, keyVersion: Int): ByteArray =
        wrapAad("sync.v1.recovery-key-wrap:", vaultId, userId, keyVersion)

    private fun wrapAad(prefix: String, vaultId: String, userId: String, keyVersion: Int): ByteArray {
        require(vaultId.isNotEmpty() && userId.isNotEmpty()) { "vaultId/userId must not be empty" }
        require(keyVersion >= AAD_KEY_VERSION) { "AAD wrap requires key_version >= 2" }
        val head = prefix.encodeToByteArray() + vaultId.encodeToByteArray() +
            byteArrayOf(0) + userId.encodeToByteArray() + byteArrayOf(0)
        val out = ByteArray(head.size + 8)
        head.copyInto(out, 0)
        var v = keyVersion.toLong()
        for (i in 7 downTo 0) {
            out[head.size + i] = (v and 0xff).toByte()
            v = v ushr 8
        }
        return out
    }

    /**
     * Builds a complete key envelope at [keyVersion].
     *
     * The passphrase wrap is always fresh (new salt + nonce). The recovery
     * wrap is fresh when [recoveryRawKey] is given; otherwise it is carried
     * over verbatim from [carryRecoveryFrom] (which may be null / have no
     * recovery fields). Carry-over is forced by the server's whole-envelope
     * PUT semantics: a passphrase change does not know the recovery key, and
     * omitting the fields would delete the recovery envelope. A carried wrap
     * keeps the AAD of the key_version it was created at; unwrap therefore
     * tries descending versions (see [unlockVaultKeyDetailed]).
     *
     * key_version 1 wraps use empty AAD (legacy / pre-rotation creation
     * state); key_version >= 2 requires [vaultId] and [userId] for the AAD.
     * The passphrase is NFC-normalized before Argon2id.
     */
    fun buildKeyEnvelope(
        passphrase: String,
        vaultKey: ByteArray,
        keyVersion: Int,
        vaultId: String? = null,
        userId: String? = null,
        recoveryRawKey: ByteArray? = null,
        carryRecoveryFrom: KeyEnvelopeDto? = null
    ): KeyEnvelopeDto {
        require(vaultKey.size == 32) { "VaultKey must be 32 bytes" }
        require(keyVersion in LEGACY_KEY_VERSION..MAX_KEY_VERSION) {
            "key_version out of range: $keyVersion"
        }
        val aad = if (keyVersion == LEGACY_KEY_VERSION) {
            ByteArray(0)
        } else {
            vaultKeyWrapAad(
                vaultId?.takeIf { it.isNotEmpty() }
                    ?: throw CryptoException("key_version >= 2 envelope requires vaultId"),
                userId?.takeIf { it.isNotEmpty() }
                    ?: throw CryptoException("key_version >= 2 envelope requires userId"),
                keyVersion
            )
        }
        val params = KdfParamsDto()
        val salt = randomBytes(32)
        val nonce = randomBytes(NONCE_BYTES)
        val masterKey = deriveMasterKey(normalizeNfc(passphrase), salt, params)
        val wrapped = try {
            xchachaEncrypt(vaultKey, aad, nonce, masterKey)
        } finally {
            masterKey.fill(0)
        }
        val recovery = when {
            recoveryRawKey != null -> wrapVaultKeyWithRecoveryKey(
                recoveryRawKey, vaultKey, keyVersion, vaultId, userId
            )
            carryRecoveryFrom?.hasRecoveryEnvelope == true ->
                carryRecoveryFrom.recoveryWrappedVaultKey!! to carryRecoveryFrom.recoveryWrapNonce!!
            else -> null
        }
        return KeyEnvelopeDto(
            kdfSalt = Base64Url.encode(salt),
            kdfParams = params,
            wrappedVaultKey = Base64Url.encode(wrapped),
            wrapNonce = Base64Url.encode(nonce),
            keyVersion = keyVersion,
            recoveryWrappedVaultKey = recovery?.first,
            recoveryWrapNonce = recovery?.second
        )
    }

    /**
     * Creates an envelope for a brand-new vault. Without [vaultId]/[userId]
     * this is the legacy v1 form (empty AAD) — that is what the create
     * request must use, because the server assigns vault_id; the caller
     * immediately rotates to v2 via PUT key-envelope CAS once the id is
     * known. With both ids, a v2 AAD-bound envelope is produced directly.
     */
    fun createKeyEnvelope(
        passphrase: String,
        vaultKey: ByteArray,
        vaultId: String? = null,
        userId: String? = null,
        recoveryRawKey: ByteArray? = null
    ): KeyEnvelopeDto {
        require((vaultId == null) == (userId == null)) {
            "vaultId and userId must be provided together"
        }
        return buildKeyEnvelope(
            passphrase = passphrase,
            vaultKey = vaultKey,
            keyVersion = if (vaultId != null) AAD_KEY_VERSION else LEGACY_KEY_VERSION,
            vaultId = vaultId,
            userId = userId,
            recoveryRawKey = recoveryRawKey
        )
    }

    /**
     * Wraps [vaultKey] under the recovery KEK (see [RecoveryKey.deriveKek]).
     * Returns (recovery_wrapped_vault_key, recovery_wrap_nonce), base64url.
     * AAD follows the same rule as the passphrase wrap: empty at
     * key_version 1, protocol recovery AAD at >= 2.
     */
    fun wrapVaultKeyWithRecoveryKey(
        recoveryRawKey: ByteArray,
        vaultKey: ByteArray,
        keyVersion: Int,
        vaultId: String? = null,
        userId: String? = null
    ): Pair<String, String> {
        require(vaultKey.size == 32) { "VaultKey must be 32 bytes" }
        val aad = if (keyVersion == LEGACY_KEY_VERSION) {
            ByteArray(0)
        } else {
            recoveryKeyWrapAad(
                vaultId?.takeIf { it.isNotEmpty() }
                    ?: throw CryptoException("key_version >= 2 envelope requires vaultId"),
                userId?.takeIf { it.isNotEmpty() }
                    ?: throw CryptoException("key_version >= 2 envelope requires userId"),
                keyVersion
            )
        }
        val nonce = randomBytes(NONCE_BYTES)
        val kek = RecoveryKey.deriveKek(recoveryRawKey)
        val wrapped = try {
            xchachaEncrypt(vaultKey, aad, nonce, kek)
        } finally {
            kek.fill(0)
        }
        return Base64Url.encode(wrapped) to Base64Url.encode(nonce)
    }

    /** Result of a successful unwrap, including which AAD actually matched. */
    class UnwrapResult(
        val vaultKey: ByteArray,
        /**
         * key_version whose AAD matched, or null when the wrap used empty
         * (v1-style) AAD. When this differs from the envelope's key_version
         * the wrap was carried over from an older rotation and should be
         * fresh-wrapped at the next opportunity ([needsRewrap]).
         */
        val matchedKeyVersion: Int?,
        val envelopeKeyVersion: Int
    ) {
        val needsRewrap: Boolean get() = matchedKeyVersion != envelopeKeyVersion
        override fun toString(): String =
            "UnwrapResult(vaultKey=***, matchedKeyVersion=$matchedKeyVersion, " +
                "envelopeKeyVersion=$envelopeKeyVersion)"
    }

    /**
     * AAD candidates for unwrapping, most specific first: the envelope's
     * own key_version, then descending versions down to 2, then empty AAD.
     *
     * Why not exact-version only: every server rotation bumps key_version,
     * but a rotation can only fresh-wrap the side whose secret it holds
     * (passphrase change cannot re-wrap the recovery envelope; recovery
     * enrollment without the passphrase cannot re-wrap the passphrase
     * envelope). The other side is carried verbatim, so its AAD still names
     * the older version. Trying descending versions keeps those envelopes
     * openable while the AAD still binds vault_id + user_id, so transplant
     * across vaults/accounts is detected. Version rollback *within* the
     * same vault is countered by the client's local key_version pin (see
     * KeyEnvelopeService), and a fallback match triggers a self-healing
     * rewrap on passphrase unlock. Each candidate is an AEAD verification;
     * key_version is capped at [MAX_KEY_VERSION], so the loop is bounded.
     */
    private fun aadCandidates(
        envelope: KeyEnvelopeDto,
        vaultId: String?,
        userId: String?,
        recovery: Boolean
    ): List<Pair<Int?, ByteArray>> {
        if (envelope.keyVersion == LEGACY_KEY_VERSION) {
            return listOf(null to ByteArray(0))
        }
        val vid = vaultId?.takeIf { it.isNotEmpty() }
            ?: throw CryptoException("key_version >= 2 envelope requires vaultId to unlock")
        val uid = userId?.takeIf { it.isNotEmpty() }
            ?: throw CryptoException("key_version >= 2 envelope requires userId to unlock")
        val out = ArrayList<Pair<Int?, ByteArray>>(envelope.keyVersion)
        for (v in envelope.keyVersion downTo AAD_KEY_VERSION) {
            out += v to if (recovery) recoveryKeyWrapAad(vid, uid, v)
                        else vaultKeyWrapAad(vid, uid, v)
        }
        // Empty-AAD fallback only on the recovery side: a v1 recovery wrap
        // carried into a v2 envelope (auto-upgrade / passphrase change) must
        // stay openable, and its per-vault random KEK makes cross-vault
        // transplant useless. The passphrase side must NOT fall back to
        // empty AAD at key_version >= 2, or a v1 wrap transplanted from
        // another vault sharing the passphrase would open. Consequently
        // recovery enrollment on a still-v1 envelope requires the
        // passphrase so the passphrase wrap can be fresh-wrapped at v2.
        if (recovery) out += null to ByteArray(0)
        return out
    }

    /**
     * Unlocks [envelope] with the master passphrase. [vaultId]/[userId] are
     * required for key_version >= 2 (AAD check) and ignored for v1, so
     * callers should always pass them when known.
     *
     * Passphrase compatibility: new envelopes are created from the
     * NFC-normalized passphrase. Legacy envelopes were created from the
     * passphrase exactly as typed, which may have been decomposed (NFD)
     * on some platforms. So try NFC first, then the raw input, then the
     * NFD form. Extra Argon2 runs only happen when the earlier candidates
     * fail and the forms actually differ.
     */
    fun unlockVaultKeyDetailed(
        passphrase: String,
        envelope: KeyEnvelopeDto,
        vaultId: String? = null,
        userId: String? = null
    ): UnwrapResult {
        validateKeyEnvelope(envelope)
        val salt = decodeEnvelopeField(envelope.kdfSalt, "kdf_salt")
        if (salt.size != 32) throw CryptoException("invalid kdf_salt length")
        val nonce = decodeEnvelopeField(envelope.wrapNonce, "wrap_nonce")
        if (nonce.size != NONCE_BYTES) throw CryptoException("invalid wrap_nonce length")
        val wrapped = decodeEnvelopeField(envelope.wrappedVaultKey, "wrapped_vault_key")
        if (wrapped.size != 32 + TAG_BYTES) throw CryptoException("invalid wrapped_vault_key length")
        val candidates = aadCandidates(envelope, vaultId, userId, recovery = false)
        val passphrases = listOf(normalizeNfc(passphrase), passphrase, normalizeNfd(passphrase)).distinct()
        var lastFailure: Exception? = null
        for (candidate in passphrases) {
            val masterKey = deriveMasterKey(candidate, salt, envelope.kdfParams)
            try {
                for ((matchedVersion, aad) in candidates) {
                    try {
                        val key = xchachaDecrypt(wrapped, aad, nonce, masterKey)
                        if (key.size != 32) {
                            key.fill(0)
                            throw CryptoException("invalid vault key length")
                        }
                        return UnwrapResult(key, matchedVersion, envelope.keyVersion)
                    } catch (e: CryptoException) {
                        throw e
                    } catch (e: Exception) {
                        lastFailure = e
                    }
                }
            } finally {
                masterKey.fill(0)
            }
        }
        throw CryptoException("incorrect passphrase or corrupted key envelope", lastFailure)
    }

    fun unlockVaultKey(
        passphrase: String,
        envelope: KeyEnvelopeDto,
        vaultId: String? = null,
        userId: String? = null
    ): ByteArray = unlockVaultKeyDetailed(passphrase, envelope, vaultId, userId).vaultKey

    /**
     * Unlocks [envelope] with the raw recovery key (32 bytes, from
     * [RecoveryKey.decode]). Throws [CryptoException] when the envelope has
     * no recovery wrap or the key does not open it.
     */
    fun unlockVaultKeyWithRecoveryKey(
        recoveryRawKey: ByteArray,
        envelope: KeyEnvelopeDto,
        vaultId: String? = null,
        userId: String? = null
    ): UnwrapResult {
        validateKeyEnvelope(envelope)
        val wrappedB64 = envelope.recoveryWrappedVaultKey
            ?: throw CryptoException("vault has no recovery envelope")
        val nonceB64 = envelope.recoveryWrapNonce
            ?: throw CryptoException("vault has no recovery envelope")
        val nonce = decodeEnvelopeField(nonceB64, "recovery_wrap_nonce")
        if (nonce.size != NONCE_BYTES) throw CryptoException("invalid recovery_wrap_nonce length")
        val wrapped = decodeEnvelopeField(wrappedB64, "recovery_wrapped_vault_key")
        if (wrapped.size != 32 + TAG_BYTES) {
            throw CryptoException("invalid recovery_wrapped_vault_key length")
        }
        val candidates = aadCandidates(envelope, vaultId, userId, recovery = true)
        val kek = RecoveryKey.deriveKek(recoveryRawKey)
        var lastFailure: Exception? = null
        try {
            for ((matchedVersion, aad) in candidates) {
                try {
                    val key = xchachaDecrypt(wrapped, aad, nonce, kek)
                    if (key.size != 32) {
                        key.fill(0)
                        throw CryptoException("invalid vault key length")
                    }
                    return UnwrapResult(key, matchedVersion, envelope.keyVersion)
                } catch (e: CryptoException) {
                    throw e
                } catch (e: Exception) {
                    lastFailure = e
                }
            }
        } finally {
            kek.fill(0)
        }
        throw CryptoException("incorrect recovery key or corrupted key envelope", lastFailure)
    }

    private fun decodeEnvelopeField(value: String, field: String): ByteArray =
        try {
            Base64Url.decode(value)
        } catch (e: IllegalArgumentException) {
            throw CryptoException("invalid $field encoding", e)
        }

    /** Validates untrusted envelope metadata before any KDF work runs. */
    fun validateKeyEnvelope(envelope: KeyEnvelopeDto) {
        if (envelope.kdfAlgorithm != "argon2id") throw CryptoException("unsupported KDF algorithm")
        if (envelope.keyVersion !in LEGACY_KEY_VERSION..MAX_KEY_VERSION) {
            throw CryptoException("unsupported key_version: ${envelope.keyVersion}")
        }
        if ((envelope.recoveryWrappedVaultKey == null) != (envelope.recoveryWrapNonce == null)) {
            throw CryptoException(
                "recovery_wrapped_vault_key and recovery_wrap_nonce must be provided together"
            )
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

    private val metaEncodeJson = Json { encodeDefaults = true }
    private val metaDecodeJson = Json { ignoreUnknownKeys = true }

    fun encryptMeta(pathKey: ByteArray, vaultId: String, fileId: String, meta: EncryptedMetaPlain): String {
        val nonce = randomBytes(NONCE_BYTES)
        val plaintext = metaEncodeJson.encodeToString(EncryptedMetaPlain.serializer(), meta).encodeToByteArray()
        val ciphertext = xchachaEncrypt(plaintext, metaAad(vaultId, fileId), nonce, pathKey)
        val encoded = Base64Url.encode(wireEnvelope(nonce, ciphertext))
        // Server hard limit (protocol section 1.4). The sync engine
        // prechecks file size before uploading, so reaching this means
        // a caller bypassed it; fail here instead of emitting a meta
        // every commit would reject. (Decrypt stays permissive above
        // this bound for legacy/foreign data.)
        if (encoded.length > SERVER_MAX_ENCRYPTED_META_CHARS) {
            throw CryptoException(
                "encrypted_meta ${encoded.length} chars exceeds server limit " +
                    "$SERVER_MAX_ENCRYPTED_META_CHARS (chunk_plain_hashes=${meta.chunkPlainHashes.size})"
            )
        }
        return encoded
    }

    fun decryptMeta(pathKey: ByteArray, vaultId: String, fileId: String, encryptedMeta: String): EncryptedMetaPlain {
        if (encryptedMeta.length > MAX_ENCRYPTED_META_CHARS) {
            throw CryptoException("encrypted meta too large")
        }
        val (nonce, ciphertext) = parseWireEnvelope(decodeEnvelopeField(encryptedMeta, "encrypted_meta"))
        val plain = xchachaDecrypt(ciphertext, metaAad(vaultId, fileId), nonce, pathKey)
        try {
            return metaDecodeJson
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
