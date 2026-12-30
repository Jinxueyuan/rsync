package com.rsync.shared.protocol

import com.rsync.shared.crypto.Base64Url
import com.rsync.shared.nowMillis

private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

fun newUlid(ms: Long = nowMillis()): String {
    val bytes = ByteArray(16)
    bytes[0] = ((ms ushr 40) and 0xff).toByte()
    bytes[1] = ((ms ushr 32) and 0xff).toByte()
    bytes[2] = ((ms ushr 24) and 0xff).toByte()
    bytes[3] = ((ms ushr 16) and 0xff).toByte()
    bytes[4] = ((ms ushr 8) and 0xff).toByte()
    bytes[5] = (ms and 0xff).toByte()
    val random = com.rsync.shared.crypto.E2eeEngine.randomBytes(10)
    random.copyInto(bytes, 6)
    // Encode 128 bits into 26 Crockford base32 chars (leading char carries 3 bits).
    val chars = CharArray(26)
    var bitPos = 0
    for (i in 25 downTo 0) {
        var value = 0
        for (b in 0 until 5) {
            val byteIndex = bitPos / 8
            val bitIndex = 7 - (bitPos % 8)
            val bit = if (byteIndex < bytes.size) (bytes[byteIndex].toInt() ushr bitIndex) and 1 else 0
            value = (value shl 1) or bit
            bitPos++
        }
        chars[i] = CROCKFORD[value]
    }
    return chars.concatToString()
}

fun newFileId(): String = "fil_" + newUlid()
fun newDeviceId(): String = "dev_" + newUlid()

fun sha256Hex(data: ByteArray): String = com.rsync.shared.crypto.Digest.sha256Hex(data)
fun sha256Hex(text: String): String = sha256Hex(text.encodeToByteArray())

fun base64UrlDecode(text: String): ByteArray = Base64Url.decode(text)
fun base64UrlEncode(data: ByteArray): String = Base64Url.encode(data)
