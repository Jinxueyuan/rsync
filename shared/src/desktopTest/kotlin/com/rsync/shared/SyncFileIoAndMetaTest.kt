package com.rsync.shared

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.EncryptedMetaPlain
import com.rsync.shared.protocol.ChangeItem
import com.rsync.shared.sync.SyncFileIo
import com.rsync.shared.sync.chunkCountForSize
import com.rsync.shared.sync.exceedsEncryptedMetaLimit
import com.rsync.shared.sync.expectedChunkPlainSize
import com.rsync.shared.sync.validateDownloadMeta
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncFileIoAndMetaTest {

    @Test
    fun sanitizeVaultIdReplacesUnsafeCharsAndHandlesEmpty() {
        assertEquals("vault_1-a.b", SyncFileIo.sanitizeVaultId("vault_1-a.b"))
        assertEquals("a_b_c", SyncFileIo.sanitizeVaultId("a/b:c"))
        assertEquals("vault", SyncFileIo.sanitizeVaultId(""))
    }

    @Test
    fun streamingHashAndChunkingMatchByteHash() = runBlocking {
        val dir = Files.createTempDirectory("rsync-fileio-test").toFile()
        try {
            val file = File(dir, "sample.bin")
            val data = ByteArray(150_000) { (it * 31).toByte() }
            file.writeBytes(data)

            assertEquals(SyncFileIo.sha256Hex(data), SyncFileIo.sha256HexStreaming(file))

            val chunks = mutableListOf<Pair<Int, ByteArray>>()
            SyncFileIo.streamChunks(file) { idx, bytes -> chunks.add(idx to bytes) }
            assertEquals(1, chunks.size)
            assertEquals(0, chunks[0].first)
            assertContentEquals(data, chunks[0].second)

            val copied = File(dir, "nested/copy.bin")
            SyncFileIo.copyFileStreaming(file, copied)
            assertContentEquals(data, copied.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun moveIntoPlaceReplacesSymlinkWithoutTouchingTarget() {
        val dir = Files.createTempDirectory("rsync-symlink-test").toFile()
        try {
            val outsideTarget = File(dir, "outside.txt").apply { writeText("original") }
            val link = File(dir, "link.txt")
            Files.createSymbolicLink(link.toPath(), outsideTarget.toPath())
            assertTrue(SyncFileIo.isSymlink(link))

            val staged = File(dir, "staged.tmp").apply { writeText("replacement") }
            SyncFileIo.moveIntoPlace(staged, link) {
                link.writeText("fallback")
            }

            assertFalse(SyncFileIo.isSymlink(link))
            assertEquals("replacement", link.readText())
            assertEquals("original", outsideTarget.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloadMetaValidationChecksCountsAndHashes() {
        val goodHash = "a".repeat(64)
        val validChange = ChangeItem(
            cursor = 1,
            fileId = "f1",
            revision = 1,
            versionId = "v1",
            op = "upsert",
            chunks = listOf(goodHash)
        )
        val validMeta = EncryptedMetaPlain(
            clientMtimeMs = 1_700_000_000_000L,
            plainSizeBytes = 1024L,
            chunkPlainHashes = listOf(goodHash)
        )
        validateDownloadMeta(validChange, validMeta)

        assertFailsWith<IllegalStateException> {
            validateDownloadMeta(validChange, validMeta.copy(plainSizeBytes = -1))
        }
        assertFailsWith<IllegalStateException> {
            validateDownloadMeta(validChange.copy(chunks = null), validMeta)
        }
        assertFailsWith<IllegalStateException> {
            validateDownloadMeta(validChange, validMeta.copy(chunkPlainHashes = listOf("bad-hash")))
        }
        assertFailsWith<IllegalStateException> {
            validateDownloadMeta(
                validChange.copy(chunks = listOf(goodHash, goodHash)),
                validMeta.copy(chunkPlainHashes = listOf(goodHash, goodHash))
            )
        }
    }

    @Test
    fun chunkMathAndEncryptedMetaLimitBoundaries() {
        assertEquals(0L, chunkCountForSize(0L))
        assertEquals(1L, chunkCountForSize(1L))
        assertEquals(1L, chunkCountForSize(E2eeEngine.CHUNK_SIZE.toLong()))
        assertEquals(2L, chunkCountForSize(E2eeEngine.CHUNK_SIZE.toLong() + 1L))
        assertEquals(E2eeEngine.CHUNK_SIZE, expectedChunkPlainSize(E2eeEngine.CHUNK_SIZE.toLong() + 5, 0))
        assertEquals(5, expectedChunkPlainSize(E2eeEngine.CHUNK_SIZE.toLong() + 5, 1))

        assertFalse(exceedsEncryptedMetaLimit(100L * 1024 * 1024, 1_700_000_000_000L))
        assertTrue(exceedsEncryptedMetaLimit(2L * 1024 * 1024 * 1024, 1_700_000_000_000L))
    }
}
