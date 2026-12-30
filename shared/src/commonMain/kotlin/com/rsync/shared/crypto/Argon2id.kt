package com.rsync.shared.crypto

/**
 * Pure Kotlin Argon2id (RFC 9106), version 0x13, supporting any salt length
 * (the protocol uses a 32-byte salt, while libsodium's high level API only accepts 16).
 */
object Argon2id {

    private const val ARGON2D = 0
    private const val ARGON2I = 1
    private const val ARGON2ID = 2
    private const val VERSION = 0x13

    data class Params(val memoryKib: Int, val iterations: Int, val parallelism: Int)

    fun hash(
        password: ByteArray,
        salt: ByteArray,
        memoryKib: Int,
        iterations: Int,
        parallelism: Int,
        outputLength: Int = 32
    ): ByteArray {
        require(memoryKib >= 8 * parallelism) { "memory too small" }
        require(iterations >= 1) { "iterations must be >= 1" }
        require(parallelism >= 1) { "parallelism must be >= 1" }
        require(salt.size >= 8) { "salt too short" }
        require(outputLength >= 4) { "output length too short" }

        val lanes = parallelism
        // Number of 1 KiB blocks rounded down to a multiple of 4 * lanes.
        val memoryBlocks = (memoryKib / (4 * lanes)) * (4 * lanes)
        val laneLength = memoryBlocks / lanes
        val segmentLength = laneLength / 4

        // H0 = H^64(LE32(p) || LE32(T) || LE32(m) || LE32(t) || LE32(v) || LE32(y) ||
        //           LE32(|P|) || P || LE32(|S|) || S || LE32(|K|) || K || LE32(|X|) || X)
        val h0Input = ByteArray(40 + password.size + salt.size)
        var pos = 0
        fun putLe32(value: Int) {
            h0Input[pos++] = (value and 0xff).toByte()
            h0Input[pos++] = ((value ushr 8) and 0xff).toByte()
            h0Input[pos++] = ((value ushr 16) and 0xff).toByte()
            h0Input[pos++] = ((value ushr 24) and 0xff).toByte()
        }
        putLe32(lanes)
        putLe32(outputLength)
        putLe32(memoryKib)
        putLe32(iterations)
        putLe32(VERSION)
        putLe32(ARGON2ID)
        putLe32(password.size)
        password.copyInto(h0Input, pos)
        pos += password.size
        putLe32(salt.size)
        salt.copyInto(h0Input, pos)
        pos += salt.size
        putLe32(0) // no secret
        putLe32(0) // no associated data
        val h0 = Blake2b.hash(h0Input, 64)
        val memory = LongArray(memoryBlocks * 128)

        // Initialize first two blocks of each lane.
        for (lane in 0 until lanes) {
            val in0 = h0 + le32(0) + le32(lane)
            val in1 = h0 + le32(1) + le32(lane)
            val b0 = hPrime(in0, 1024)
            val b1 = hPrime(in1, 1024)
            bytesToBlock(b0, memory, (lane * laneLength) * 128)
            bytesToBlock(b1, memory, (lane * laneLength + 1) * 128)
        }

        val zeroBlock = LongArray(128)

        for (pass in 0 until iterations) {
            for (slice in 0 until 4) {
                for (lane in 0 until lanes) {
                    val dataIndependent = pass == 0 && slice < 2
                    val startIndex = if (pass == 0 && slice == 0) 2 else 0
                    val inputBlock = LongArray(128)
                    val addressBlock = LongArray(128)
                    val compressed = LongArray(128)
                    if (dataIndependent) {
                        inputBlock[0] = pass.toLong()
                        inputBlock[1] = lane.toLong()
                        inputBlock[2] = slice.toLong()
                        inputBlock[3] = memoryBlocks.toLong()
                        inputBlock[4] = iterations.toLong()
                        inputBlock[5] = ARGON2ID.toLong()
                    }
                    var generatedAddresses = false
                    val laneBase = lane * laneLength

                    for (i in startIndex until segmentLength) {
                        val currentColumn = slice * segmentLength + i
                        val prevColumn =
                            if (currentColumn % laneLength == 0) laneLength - 1 else currentColumn - 1
                        val prevBlockIndex = laneBase + prevColumn

                        var j1: Long
                        var j2: Long
                        if (dataIndependent) {
                            if (i % 128 == 0 || !generatedAddresses) {
                                if (i % 128 == 0) {
                                    inputBlock[6] += 1
                                } else if (!generatedAddresses) {
                                    inputBlock[6] = 1
                                }
                                addressBlock.fill(0)
                                compressBlock(zeroBlock, inputBlock, compressed, false)
                                compressBlock(zeroBlock, compressed, addressBlock, false)
                                generatedAddresses = true
                            }
                            val pseudo = addressBlock[i % 128]
                            j1 = pseudo and 0xffffffffL
                            j2 = (pseudo ushr 32) and 0xffffffffL
                        } else {
                            val pseudo = memory[prevBlockIndex * 128]
                            j1 = pseudo and 0xffffffffL
                            j2 = (pseudo ushr 32) and 0xffffffffL
                        }

                        val refLane =
                            if (pass == 0 && slice == 0) lane else (j2 % lanes).toInt()
                        val sameLane = refLane == lane
                        val refAreaSize: Int = if (pass == 0) {
                            if (slice == 0) {
                                i - 1
                            } else if (sameLane) {
                                slice * segmentLength + i - 1
                            } else {
                                slice * segmentLength + (if (i == 0) -1 else 0)
                            }
                        } else {
                            if (sameLane) {
                                laneLength - segmentLength + i - 1
                            } else {
                                laneLength - segmentLength + (if (i == 0) -1 else 0)
                            }
                        }

                        // Non-negative reference area size for the very first data blocks.
                        val area = if (refAreaSize <= 0) 1 else refAreaSize
                        val relRaw = ((j1 * j1) ushr 32)
                        val rel = (area.toLong() * relRaw) ushr 32
                        val relativePosition = area - 1 - rel.toInt()
                        val startPosition = if (pass != 0) {
                            if (slice == 3) 0 else (slice + 1) * segmentLength
                        } else {
                            0
                        }
                        val refColumn = (startPosition + relativePosition) % laneLength
                        val refBlockIndex = refLane * laneLength + refColumn
                        val currentBlockIndex = laneBase + currentColumn
                        val currentOffset = currentBlockIndex * 128
                        fillBlock(
                            memory, prevBlockIndex * 128, refBlockIndex * 128,
                            currentOffset, pass != 0
                        )
                    }
                }
            }
        }

        // Finalization: XOR the last block of every lane, then H'(result, tagLength).
        val finalBlock = LongArray(128)
        for (lane in 0 until lanes) {
            val lastOffset = (lane * laneLength + laneLength - 1) * 128
            for (w in 0 until 128) {
                finalBlock[w] = finalBlock[w] xor memory[lastOffset + w]
            }
        }
        val finalBytes = ByteArray(1024)
        for (w in 0 until 128) {
            val v = finalBlock[w]
            for (b in 0 until 8) {
                finalBytes[w * 8 + b] = (v ushr (8 * b)).toByte()
            }
        }
        return hPrime(finalBytes, outputLength)
    }

    private fun le32(value: Int): ByteArray = byteArrayOf(
        (value and 0xff).toByte(),
        ((value ushr 8) and 0xff).toByte(),
        ((value ushr 16) and 0xff).toByte(),
        ((value ushr 24) and 0xff).toByte()
    )

    private fun hPrime(input: ByteArray, outputLength: Int): ByteArray {
        if (outputLength <= 64) {
            val b = Blake2b(outputLength)
            b.update(le32(outputLength))
            b.update(input)
            return b.finish()
        }
        val r = (outputLength + 31) / 32 - 2
        val out = ByteArray(outputLength)
        var v = Blake2b(64).apply {
            update(le32(outputLength))
            update(input)
        }.finish()
        var pos = 0
        for (i in 0 until r) {
            v.copyInto(out, pos, 0, 32)
            pos += 32
            if (i != r - 1) {
                v = Blake2b.hash(v, 64)
            }
        }
        // Last block uses hash with remaining length.
        val remaining = outputLength - 32 * r
        val last = Blake2b.hash(v, remaining)
        last.copyInto(out, pos, 0, remaining)
        return out
    }

    private fun bytesToBlock(bytes: ByteArray, memory: LongArray, offset: Int) {
        var p = 0
        for (i in 0 until 128) {
            var v = 0L
            for (b in 0 until 8) {
                v = v or ((bytes[p++].toLong() and 0xff) shl (8 * b))
            }
            memory[offset + i] = v
        }
    }

    private fun compressBlock(prev: LongArray, ref: LongArray, out: LongArray, withXor: Boolean) {
        val r = LongArray(128)
        for (i in 0 until 128) {
            r[i] = prev[i] xor ref[i]
        }
        val saved = r.copyOf()
        applyPermutation(r)
        if (withXor) {
            for (i in 0 until 128) out[i] = saved[i] xor r[i] xor out[i]
        } else {
            for (i in 0 until 128) out[i] = saved[i] xor r[i]
        }
    }

    private fun applyPermutation(r: LongArray) {
        // Apply P to each row of 16 qwords.
        for (row in 0 until 8) {
            val base = row * 16
            pRound16(
                r, base, base + 1, base + 2, base + 3, base + 4, base + 5, base + 6, base + 7,
                base + 8, base + 9, base + 10, base + 11, base + 12, base + 13, base + 14, base + 15
            )
        }
        // Apply P to each column (2 qwords from each of the 8 rows).
        for (col in 0 until 8) {
            val b = col * 2
            pRound16(
                r, b, b + 1, b + 16, b + 17, b + 32, b + 33, b + 48, b + 49,
                b + 64, b + 65, b + 80, b + 81, b + 96, b + 97, b + 112, b + 113
            )
        }
    }

    /**
     * Argon2 compression function G(prev, ref) optionally XORed into existing current block.
     */
    private fun fillBlock(memory: LongArray, prevOffset: Int, refOffset: Int, outOffset: Int, withXor: Boolean) {
        val r = LongArray(128)
        val saved = LongArray(128)
        for (i in 0 until 128) {
            val v = memory[prevOffset + i] xor memory[refOffset + i]
            r[i] = v
            saved[i] = v
        }
        applyPermutation(r)
        if (withXor) {
            for (i in 0 until 128) {
                memory[outOffset + i] = saved[i] xor r[i] xor memory[outOffset + i]
            }
        } else {
            for (i in 0 until 128) {
                memory[outOffset + i] = saved[i] xor r[i]
            }
        }
    }

    private fun fBlaMka(x: Long, y: Long): Long {
        return x + y + 2L * (x and 0xffffffffL) * (y and 0xffffffffL)
    }

    private fun rotr(value: Long, bits: Int): Long = (value ushr bits) or (value shl (64 - bits))

    private fun pRound16(
        v: LongArray,
        i0: Int, i1: Int, i2: Int, i3: Int, i4: Int, i5: Int, i6: Int, i7: Int,
        i8: Int, i9: Int, i10: Int, i11: Int, i12: Int, i13: Int, i14: Int, i15: Int
    ) {
        val w = longArrayOf(
            v[i0], v[i1], v[i2], v[i3], v[i4], v[i5], v[i6], v[i7],
            v[i8], v[i9], v[i10], v[i11], v[i12], v[i13], v[i14], v[i15]
        )
        g(w, 0, 4, 8, 12)
        g(w, 1, 5, 9, 13)
        g(w, 2, 6, 10, 14)
        g(w, 3, 7, 11, 15)
        g(w, 0, 5, 10, 15)
        g(w, 1, 6, 11, 12)
        g(w, 2, 7, 8, 13)
        g(w, 3, 4, 9, 14)
        v[i0] = w[0]; v[i1] = w[1]; v[i2] = w[2]; v[i3] = w[3]
        v[i4] = w[4]; v[i5] = w[5]; v[i6] = w[6]; v[i7] = w[7]
        v[i8] = w[8]; v[i9] = w[9]; v[i10] = w[10]; v[i11] = w[11]
        v[i12] = w[12]; v[i13] = w[13]; v[i14] = w[14]; v[i15] = w[15]
    }

    private fun g(v: LongArray, a: Int, b: Int, c: Int, d: Int) {
        v[a] = fBlaMka(v[a], v[b])
        v[d] = rotr(v[d] xor v[a], 32)
        v[c] = fBlaMka(v[c], v[d])
        v[b] = rotr(v[b] xor v[c], 24)
        v[a] = fBlaMka(v[a], v[b])
        v[d] = rotr(v[d] xor v[a], 16)
        v[c] = fBlaMka(v[c], v[d])
        v[b] = rotr(v[b] xor v[c], 63)
    }
}
