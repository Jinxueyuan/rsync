package com.rsync.shared.crypto

/**
 * Pure Kotlin SHA-256 / HMAC-SHA256 / HKDF-Expand helpers so the E2EE engine can run
 * identically on Android and Desktop without depending on platform JCA APIs.
 */
object Digest {

    private val K = longArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
    )

    fun sha256(data: ByteArray): ByteArray {
        var h0 = 0x6a09e667
        var h1 = 0xbb67ae85u.toInt()
        var h2 = 0x3c6ef372
        var h3 = 0xa54ff53au.toInt()
        var h4 = 0x510e527f
        var h5 = 0x9b05688cu.toInt()
        var h6 = 0x1f83d9ab
        var h7 = 0x5be0cd19

        val bitLen = data.size.toLong() * 8
        val paddedLen = ((data.size + 9 + 63) / 64) * 64
        val padded = ByteArray(paddedLen)
        data.copyInto(padded, 0)
        padded[data.size] = 0x80.toByte()
        for (i in 0 until 8) {
            padded[paddedLen - 1 - i] = ((bitLen ushr (8 * i)) and 0xff).toByte()
        }

        val w = IntArray(64)
        var offset = 0
        while (offset < paddedLen) {
            for (i in 0 until 16) {
                val j = offset + i * 4
                w[i] = ((padded[j].toInt() and 0xff) shl 24) or
                    ((padded[j + 1].toInt() and 0xff) shl 16) or
                    ((padded[j + 2].toInt() and 0xff) shl 8) or
                    (padded[j + 3].toInt() and 0xff)
            }
            for (i in 16 until 64) {
                val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
                val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }
            var a = h0
            var b = h1
            var c = h2
            var d = h3
            var e = h4
            var f = h5
            var g = h6
            var h = h7
            for (i in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val temp1 = h + s1 + ch + K[i].toInt() + w[i]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val temp2 = s0 + maj
                h = g
                g = f
                f = e
                e = d + temp1
                d = c
                c = b
                b = a
                a = temp1 + temp2
            }
            h0 += a
            h1 += b
            h2 += c
            h3 += d
            h4 += e
            h5 += f
            h6 += g
            h7 += h
            offset += 64
        }
        val out = ByteArray(32)
        val hs = intArrayOf(h0, h1, h2, h3, h4, h5, h6, h7)
        for (i in 0 until 8) {
            out[i * 4] = (hs[i] ushr 24).toByte()
            out[i * 4 + 1] = (hs[i] ushr 16).toByte()
            out[i * 4 + 2] = (hs[i] ushr 8).toByte()
            out[i * 4 + 3] = hs[i].toByte()
        }
        // `padded` holds a copy of the input (which may be key material
        // via HMAC); do not leave it for the GC.
        padded.fill(0)
        w.fill(0)
        hs.fill(0)
        return out
    }

    private fun Int.rotateRight(bits: Int): Int = (this ushr bits) or (this shl (32 - bits))

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val blockSize = 64
        // Only a hashed key copy is ours to wipe; never wipe the caller's key.
        val hashedKey = if (key.size > blockSize) sha256(key) else null
        val k = hashedKey ?: key
        val ipad = ByteArray(blockSize)
        val opad = ByteArray(blockSize)
        try {
            for (i in 0 until blockSize) {
                val kb = if (i < k.size) k[i].toInt() and 0xff else 0
                ipad[i] = (kb xor 0x36).toByte()
                opad[i] = (kb xor 0x5c).toByte()
            }
            val innerInput = ipad + data
            val inner = try {
                sha256(innerInput)
            } finally {
                innerInput.fill(0)
            }
            val outerInput = opad + inner
            try {
                return sha256(outerInput)
            } finally {
                outerInput.fill(0)
                inner.fill(0)
            }
        } finally {
            ipad.fill(0)
            opad.fill(0)
            hashedKey?.fill(0)
        }
    }

    /** HKDF-Expand(SHA-256) with the PRK supplied directly (matches the protocol spec). */
    fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val hashLen = 32
        // RFC 5869: L <= 255 * HashLen; the counter is a single octet, so
        // a larger length would silently wrap it and repeat key material.
        require(length in 1..(255 * hashLen)) { "hkdfExpand length out of range: $length" }
        require(prk.isNotEmpty()) { "hkdfExpand prk must not be empty" }
        val n = (length + hashLen - 1) / hashLen
        val okm = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        try {
            for (i in 1..n) {
                val input = t + info + byteArrayOf(i.toByte())
                val next = try {
                    hmacSha256(prk, input)
                } finally {
                    input.fill(0)
                }
                t.fill(0)
                t = next
                val take = minOf(hashLen, length - pos)
                t.copyInto(okm, pos, 0, take)
                pos += take
            }
            return okm
        } catch (e: Throwable) {
            okm.fill(0)
            throw e
        } finally {
            t.fill(0)
        }
    }

    /** HKDF-Extract(SHA-256), RFC 5869 section 2.2. */
    fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        // RFC 5869: an absent salt is HashLen zeros.
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        return hmacSha256(effectiveSalt, ikm)
    }

    /**
     * Full HKDF-SHA256 (Extract + Expand), RFC 5869. New derivations must
     * use this; [hkdfExpand] alone (IKM used directly as PRK) only remains
     * for the pre-existing vault subkey derivation, whose wire format is
     * already deployed.
     */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hkdfExtract(salt, ikm)
        try {
            return hkdfExpand(prk, info, length)
        } finally {
            prk.fill(0)
        }
    }

    fun sha256Hex(data: ByteArray): String = hexLower(sha256(data))

    fun hmacSha256Hex(key: ByteArray, data: ByteArray): String = hexLower(hmacSha256(key, data))

    fun hexLower(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0f]
        }
        return chars.concatToString()
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }
}

/** Unpadded base64url (RFC 4648 section 5). */
object Base64Url {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val DECODE = IntArray(128) { -1 }.also { table ->
        for (i in ALPHABET.indices) table[ALPHABET[i].code] = i
    }

    fun encode(data: ByteArray): String {
        val sb = StringBuilder((data.size * 4 + 2) / 3)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xff
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xff else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xff else 0
            sb.append(ALPHABET[b0 ushr 2])
            sb.append(ALPHABET[((b0 and 3) shl 4) or (b1 ushr 4)])
            if (i + 1 < data.size) sb.append(ALPHABET[((b1 and 15) shl 2) or (b2 ushr 6)])
            if (i + 2 < data.size) sb.append(ALPHABET[b2 and 63])
            i += 3
        }
        return sb.toString()
    }

    /**
     * Strict decode: no whitespace, no standard-alphabet '+'/'/', length
     * mod 4 != 1, and the unused trailing bits of the final character must
     * be zero (canonical encoding). Correct '=' padding is still accepted
     * for compatibility, although [encode] never emits it and all stored
     * data (key envelopes, encrypted path/meta, secure-store values) is
     * unpadded canonical base64url, so this does not affect existing data.
     */
    fun decode(input: String): ByteArray {
        var dataLength = input.length
        var padding = 0
        while (dataLength > 0 && input[dataLength - 1] == '=') {
            dataLength--
            padding++
        }
        require(padding <= 2) { "invalid base64url padding" }
        if (padding > 0) {
            require(input.length % 4 == 0) { "invalid base64url padding" }
            // One pad implies 3 data chars in the last group, two pads 2.
            require(dataLength % 4 == 4 - padding) { "invalid base64url padding" }
        }
        require(dataLength % 4 != 1) { "invalid base64url length" }
        // Canonical form: bits that carry no data in the last character
        // must be zero (2 chars -> 4 spare bits, 3 chars -> 2 spare bits).
        if (dataLength > 0) {
            val spareBits = when (dataLength % 4) {
                2 -> 4
                3 -> 2
                else -> 0
            }
            if (spareBits > 0) {
                val last = input[dataLength - 1].code
                require(last < 128 && DECODE[last] >= 0) { "invalid base64url character" }
                require(DECODE[last] and ((1 shl spareBits) - 1) == 0) {
                    "non-canonical base64url trailing bits"
                }
            }
        }
        val out = ByteArray(dataLength * 3 / 4)
        var buffer = 0
        var bits = 0
        var pos = 0
        for (index in 0 until dataLength) {
            val code = input[index].code
            require(code < 128 && DECODE[code] >= 0) { "invalid base64url character" }
            buffer = (buffer shl 6) or DECODE[code]
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[pos++] = ((buffer ushr bits) and 0xff).toByte()
            }
        }
        return out.copyOf(pos)
    }
}
