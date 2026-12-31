package com.rsync.shared.crypto

/**
 * BLAKE2b implementation (unkeyed, digest length 1..64) used by Argon2id.
 */
class Blake2b(private val outLen: Int) {
    private val h = LongArray(8)
    private val buffer = ByteArray(128)
    // Reused compression scratch instead of allocating per block.
    private val m = LongArray(16)
    private val v = LongArray(16)
    private var bufferLen = 0
    private var totalLow = 0L
    private var finished = false

    init {
        require(outLen in 1..64) { "invalid blake2b output length" }
        IV.copyInto(h)
        h[0] = h[0] xor (0x01010000L xor outLen.toLong())
    }

    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        check(!finished) { "Blake2b instance already finished" }
        var pos = offset
        val end = offset + length
        while (pos < end) {
            if (bufferLen == 128) {
                totalLow += 128
                compress(false)
                bufferLen = 0
            }
            val take = minOf(128 - bufferLen, end - pos)
            data.copyInto(buffer, bufferLen, pos, pos + take)
            bufferLen += take
            pos += take
        }
    }

    fun finish(): ByteArray {
        check(!finished) { "Blake2b instance already finished" }
        finished = true
        totalLow += bufferLen
        for (i in bufferLen until 128) buffer[i] = 0
        compress(true)
        val out = ByteArray(outLen)
        var idx = 0
        for (i in 0 until 8) {
            val word = h[i]
            for (j in 0 until 8) {
                if (idx < outLen) {
                    out[idx++] = (word ushr (8 * j)).toByte()
                }
            }
        }
        // Input may be key material (Argon2 password block); wipe state.
        h.fill(0)
        buffer.fill(0)
        m.fill(0)
        v.fill(0)
        return out
    }

    private fun compress(last: Boolean) {
        for (i in 0 until 16) {
            var v = 0L
            for (j in 7 downTo 0) {
                v = (v shl 8) or (buffer[i * 8 + j].toLong() and 0xff)
            }
            m[i] = v
        }
        for (i in 0 until 8) {
            v[i] = h[i]
            v[i + 8] = IV[i]
        }
        v[12] = v[12] xor totalLow
        if (last) v[14] = v[14].inv()

        for (round in 0 until 12) {
            val s = SIGMA[round % 10]
            g(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
            g(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
            g(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
            g(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
            g(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
            g(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
            g(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
            g(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
        }

        for (i in 0 until 8) {
            h[i] = h[i] xor v[i] xor v[i + 8]
        }
    }

    private fun g(v: LongArray, a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
        v[a] = v[a] + v[b] + x
        v[d] = rotateRight(v[d] xor v[a], 32)
        v[c] = v[c] + v[d]
        v[b] = rotateRight(v[b] xor v[c], 24)
        v[a] = v[a] + v[b] + y
        v[d] = rotateRight(v[d] xor v[a], 16)
        v[c] = v[c] + v[d]
        v[b] = rotateRight(v[b] xor v[c], 63)
    }

    private fun rotateRight(value: Long, bits: Int): Long {
        return (value ushr bits) or (value shl (64 - bits))
    }

    companion object {
        private val SIGMA = arrayOf(
            intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
            intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
            intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
            intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
            intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
            intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
            intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
            intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
            intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
            intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0)
        )

        private val IV = longArrayOf(
            0x6a09e667f3bcc908UL.toLong(),
            0xbb67ae8584caa73bUL.toLong(),
            0x3c6ef372fe94f82bUL.toLong(),
            0xa54ff53a5f1d36f1UL.toLong(),
            0x510e527fade682d1UL.toLong(),
            0x9b05688c2b3e6c1fUL.toLong(),
            0x1f83d9abfb41bd6bUL.toLong(),
            0x5be0cd19137e2179UL.toLong()
        )

        fun hash(data: ByteArray, outLen: Int): ByteArray {
            val b = Blake2b(outLen)
            b.update(data)
            return b.finish()
        }
    }
}
