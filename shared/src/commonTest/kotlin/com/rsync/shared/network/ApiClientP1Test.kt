package com.rsync.shared.network

import com.rsync.shared.protocol.isSha256Hex
import com.rsync.shared.protocol.isValidId
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApiClientP1Test {

    private val validHash = "a".repeat(64)

    @Test
    fun pathSegmentEncoding() {
        assertEquals("vlt_01JABC-xyz", encodePathSegment("vlt_01JABC-xyz"))
        assertEquals("a%2Fb%3Fc%23d%20e%25f", encodePathSegment("a/b?c#d e%f"))
        // '.' is a valid pchar and is not encoded; ".." is stopped by ID
        // validation instead (see idFormatValidation).
        assertEquals("..%2Fetc", encodePathSegment("../etc"))
    }

    @Test
    fun idFormatValidation() {
        assertTrue(isValidId("vlt_01J9Z3K7Q8X2M4N6P8R0T2V4W6"))
        assertTrue(isValidId("fil_test"))
        assertTrue(isValidId("ses-abc_123"))
        for (bad in listOf(
            "", "../etc", "..", ".", "a/b", "a\\b", "a?b", "a#b", "a b",
            "a\tb", "a\nb", "a%2Fb", "a.b", "é", "a".repeat(129)
        )) {
            assertFalse(isValidId(bad), "id should be rejected: $bad")
        }
    }

    @Test
    fun sha256HexValidation() {
        assertTrue(isSha256Hex(validHash))
        assertTrue(isSha256Hex("0123456789abcdef".repeat(4)))
        for (bad in listOf(
            "", "A".repeat(64), "a".repeat(63), "a".repeat(65),
            "g".repeat(64), "../" + "a".repeat(61), "a".repeat(63) + " "
        )) {
            assertFalse(isSha256Hex(bad), "hash should be rejected: $bad")
        }
    }

    @Test
    fun invalidIdsAndHashesRejectedBeforeRequest() = runBlocking<Unit> {
        // None of these may reach the network: validation throws first.
        val client = ApiClient("https://example.com")
        try {
            assertFailsWith<IllegalArgumentException> { client.downloadBlob("../vault", validHash) }
            assertFailsWith<IllegalArgumentException> { client.downloadBlob("vlt_ok", "ZZZ") }
            assertFailsWith<IllegalArgumentException> { client.downloadBlob("vlt_ok", validHash.uppercase()) }
            assertFailsWith<IllegalArgumentException> {
                client.uploadBlob("vlt_ok", validHash, ByteArray(MAX_BLOB_RESPONSE_BYTES + 1))
            }
            assertFailsWith<IllegalArgumentException> { client.uploadBlob("vlt ok", validHash, byteArrayOf(1)) }
            assertFailsWith<IllegalArgumentException> { client.missingBlobs("vlt_ok", listOf("not-a-hash")) }
            assertFailsWith<IllegalArgumentException> { client.revokeSession("ses/evil") }
            assertFailsWith<IllegalArgumentException> { client.getKeyEnvelope("vlt?evil") }
            assertFailsWith<IllegalArgumentException> { client.changes("vlt_ok", afterCursor = -1) }
            assertFailsWith<IllegalArgumentException> { client.changes("vlt_ok", afterCursor = 0, limit = 0) }
            assertFailsWith<IllegalArgumentException> { client.versions("vlt_ok", "../file") }
            assertFailsWith<IllegalArgumentException> { client.deleteVault("vlt#evil") }
            // Empty missing-blobs is a local no-op, not a server round-trip.
            assertEquals(emptyList(), client.missingBlobs("vlt_ok", emptyList()))
        } finally {
            client.close()
        }
    }

    @Test
    fun blobCapCoversChunkWire() {
        // Server MAX_CHUNK_BYTES = 2 MiB plaintext + 41 wire overhead.
        assertTrue(MAX_BLOB_RESPONSE_BYTES > 2 * 1024 * 1024 + 41)
        assertEquals(2 * 1024 * 1024 + 64 * 1024, MAX_BLOB_RESPONSE_BYTES)
    }

    @Test
    fun readChannelLimitedEnforcesCap() = runBlocking<Unit> {
        // Writer runs concurrently: ByteChannel buffers at most 1 MiB, so
        // writing a multi-MiB body before reading would deadlock (in real
        // use the network writer and this reader are concurrent too).
        suspend fun readFrom(bytes: ByteArray, limit: Int, truncate: Boolean = false): ByteArray =
            coroutineScope {
                val channel = ByteChannel(autoFlush = true)
                val writer = async {
                    try {
                        channel.writeFully(bytes)
                        channel.close()
                    } catch (_: Exception) {
                        // Reader cancelled the channel (oversize): expected.
                    }
                }
                try {
                    readChannelLimited(channel, limit, truncate)
                } finally {
                    writer.cancel()
                }
            }
        val data = ByteArray(1000) { (it % 251).toByte() }
        assertContentEquals(data, readFrom(data, limit = 1000))
        assertContentEquals(ByteArray(0), readFrom(ByteArray(0), limit = 10))

        val error = assertFailsWith<ApiException> {
            readFrom(data, limit = 999)
        }
        assertEquals("response_too_large", error.code)

        // Truncation mode (error bodies) returns the first `limit` bytes.
        assertContentEquals(
            data.copyOf(10),
            readFrom(data, limit = 10, truncate = true)
        )

        // A body far above the cap is rejected without buffering it all:
        // the reader stops as soon as the limit is exceeded.
        val big = ByteArray(MAX_BLOB_RESPONSE_BYTES + 1024 * 1024)
        assertFailsWith<ApiException> {
            readFrom(big, limit = MAX_BLOB_RESPONSE_BYTES)
        }
    }
}
