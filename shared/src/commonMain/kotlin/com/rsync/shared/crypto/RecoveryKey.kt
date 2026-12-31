package com.rsync.shared.crypto

/**
 * Recovery key: a 256-bit random secret the user keeps offline (paper /
 * password manager). It wraps the same VaultKey as the master passphrase
 * (see [E2eeEngine.wrapVaultKeyWithRecoveryKey]), so losing the passphrase
 * does not mean losing the vault. The server only ever sees the wrapped
 * envelope fields `recovery_wrapped_vault_key` / `recovery_wrap_nonce`.
 *
 * Display encoding (version 1):
 * ```
 * payload = 0x01 || rawKey(32B) || checksum(2B)        -- 35 bytes
 * checksum = SHA-256(UTF8("sync.v1.recovery-key-checksum:") || 0x01 || rawKey)[0..2)
 * text = Base32-RFC4648(payload)                       -- 56 chars, A-Z2-7, no padding
 * shown grouped by 4: XXXX-XXXX-... (14 groups)
 * ```
 * 35 bytes is exactly 280 bits = 56 Base32 chars, so there are no spare
 * trailing bits to canonicalize. The 16-bit checksum catches transcription
 * errors before any server round-trip; it is an error-detection code, not
 * a security boundary (the AEAD tag on the wrapped VaultKey is).
 *
 * Decoding is tolerant of letter case, hyphens and whitespace anywhere,
 * and of the two classic transcription confusions `0`->`O` and `1`->`I`
 * (neither digit is in the Base32 alphabet). Anything else is rejected.
 *
 * KEK derivation (domain-separated, full HKDF-SHA256 per RFC 5869):
 * ```
 * KEK = HKDF-SHA256(IKM = rawKey, salt = 32 zero bytes,
 *                   info = UTF8("sync.v1.recovery-kek"), L = 32)
 * ```
 * The raw key is already 256 bits of CSPRNG output, so no memory-hard KDF
 * is needed (unlike the human passphrase); HKDF here only provides domain
 * separation so the displayed secret is never used as an AEAD key directly
 * and can be re-derived for other purposes under different `info` labels.
 */
object RecoveryKey {
    const val RAW_KEY_BYTES = 32
    private const val VERSION_BYTE: Byte = 0x01
    private const val CHECKSUM_BYTES = 2
    private const val PAYLOAD_BYTES = 1 + RAW_KEY_BYTES + CHECKSUM_BYTES // 35
    private const val ENCODED_CHARS = PAYLOAD_BYTES * 8 / 5 // 56
    private const val GROUP_CHARS = 4

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val DECODE = IntArray(128) { -1 }.also { table ->
        for (i in ALPHABET.indices) table[ALPHABET[i].code] = i
    }

    /** A freshly generated recovery key. [display] is what the user saves. */
    class Generated(val rawKey: ByteArray, val display: String) {
        // The display string IS the secret; never let it reach logs.
        override fun toString(): String = "GeneratedRecoveryKey(***)"
    }

    /** Generates a new recovery key. Caller owns (and must wipe) [Generated.rawKey]. */
    fun generate(): Generated {
        val raw = E2eeEngine.randomBytes(RAW_KEY_BYTES)
        return Generated(raw, encode(raw))
    }

    /** Encodes [rawKey] (32 bytes) to the grouped display string. */
    fun encode(rawKey: ByteArray): String {
        require(rawKey.size == RAW_KEY_BYTES) { "recovery key must be $RAW_KEY_BYTES bytes" }
        val payload = ByteArray(PAYLOAD_BYTES)
        payload[0] = VERSION_BYTE
        rawKey.copyInto(payload, 1)
        checksum(rawKey).copyInto(payload, 1 + RAW_KEY_BYTES)
        val encoded = base32Encode(payload)
        payload.fill(0)
        return encoded.chunked(GROUP_CHARS).joinToString("-")
    }

    /**
     * Decodes a user-typed recovery key back to the 32 raw bytes.
     * Throws [CryptoException] on wrong length, bad characters, unknown
     * version byte, or checksum mismatch (i.e. a transcription error).
     */
    fun decode(input: String): ByteArray {
        val cleaned = StringBuilder(ENCODED_CHARS)
        for (c in input) {
            when {
                c == '-' || c.isWhitespace() -> Unit // grouping / spacing is cosmetic
                c == '0' -> cleaned.append('O')
                c == '1' -> cleaned.append('I')
                else -> cleaned.append(c.uppercaseChar())
            }
        }
        if (cleaned.length != ENCODED_CHARS) {
            throw CryptoException(
                "invalid recovery key length: expected $ENCODED_CHARS characters"
            )
        }
        val payload = base32Decode(cleaned.toString())
        try {
            if (payload[0] != VERSION_BYTE) {
                throw CryptoException("unsupported recovery key version")
            }
            val raw = payload.copyOfRange(1, 1 + RAW_KEY_BYTES)
            val expected = checksum(raw)
            val actual = payload.copyOfRange(1 + RAW_KEY_BYTES, PAYLOAD_BYTES)
            if (!Digest.constantTimeEquals(expected, actual)) {
                raw.fill(0)
                throw CryptoException("recovery key checksum mismatch")
            }
            return raw
        } finally {
            payload.fill(0)
        }
    }

    /** Derives the key-encryption key; see the class doc for the exact HKDF. */
    fun deriveKek(rawKey: ByteArray): ByteArray {
        require(rawKey.size == RAW_KEY_BYTES) { "recovery key must be $RAW_KEY_BYTES bytes" }
        return Digest.hkdf(
            ikm = rawKey,
            salt = ByteArray(32),
            info = "sync.v1.recovery-kek".encodeToByteArray(),
            length = 32
        )
    }

    private fun checksum(rawKey: ByteArray): ByteArray {
        val input = "sync.v1.recovery-key-checksum:".encodeToByteArray() +
            byteArrayOf(VERSION_BYTE) + rawKey
        try {
            return Digest.sha256(input).copyOf(CHECKSUM_BYTES)
        } finally {
            input.fill(0)
        }
    }

    private fun base32Encode(data: ByteArray): String {
        val sb = StringBuilder(data.size * 8 / 5)
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(ALPHABET[(buffer ushr bits) and 31])
            }
        }
        if (bits > 0) sb.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }

    private fun base32Decode(text: String): ByteArray {
        val out = ByteArray(text.length * 5 / 8)
        var buffer = 0
        var bits = 0
        var pos = 0
        for (c in text) {
            val code = c.code
            if (code >= 128 || DECODE[code] < 0) {
                out.fill(0)
                throw CryptoException("invalid recovery key character")
            }
            buffer = (buffer shl 5) or DECODE[code]
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[pos++] = ((buffer ushr bits) and 0xff).toByte()
            }
        }
        return out
    }
}
