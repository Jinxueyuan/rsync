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

/**
 * Basic ID format check for values interpolated into URL paths
 * (vaultId / fileId / sessionId / ...). Real IDs are `<prefix>_<ULID>`
 * (e.g. `vlt_01J...`, `fil_...`, `ses_...`); this deliberately accepts
 * the wider `[A-Za-z0-9_-]{1,128}` set so test doubles and future ID
 * schemes keep working, while rejecting anything that could alter the
 * request path: `/`, `..`, `?`, `#`, `%`, whitespace and control chars.
 * Callers must still percent-encode the segment (defense in depth).
 */
fun isValidId(value: String): Boolean =
    value.length in 1..128 && value.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-'
    }

fun requireValidId(name: String, value: String): String {
    require(isValidId(value)) { "invalid $name format" }
    return value
}

/** Lower-case 64-char SHA-256 hex, exactly as the server requires. */
fun isSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

fun requireSha256Hex(name: String, value: String): String {
    require(isSha256Hex(value)) { "invalid $name: expected lower-case sha256 hex" }
    return value
}
