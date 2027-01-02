package com.rsync.shared

import com.rsync.shared.crypto.Digest
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.EncryptedMetaPlain
import com.rsync.shared.db.ChunkRef
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.encodeChunks
import com.rsync.shared.db.openSyncDatabase
import com.rsync.shared.network.ApiClient
import com.rsync.shared.protocol.ChangeItem
import com.rsync.shared.protocol.ChangesResponse
import com.rsync.shared.protocol.CommitResponse
import com.rsync.shared.protocol.CommitResultItem
import com.rsync.shared.protocol.MissingBlobsResponse
import com.rsync.shared.protocol.SyncTokenResponse
import com.rsync.shared.sync.SyncEngine
import com.rsync.shared.sync.ThreeWayMerge
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P2 regression tests (sync/merge): strict-UTF-8 merge eligibility,
 * LCS prefix/suffix trimming, base-snapshot cap alignment, directory
 * delete/move-out propagation, engine start/stop guards, symlink /
 * case-collision / NFD handling, and the state-summary projection.
 * The fake server mirrors SyncEngineP1Test's in-memory REST fake.
 */
class SyncEngineP2Test {

    private val vaultId = "vlt_test"
    private val deviceId = "dev_test"

    private inner class FakeServer {
        val changes = Collections.synchronizedList(mutableListOf<ChangeItem>())
        val blobs = ConcurrentHashMap<String, ByteArray>()
        val commitBodies = Collections.synchronizedList(mutableListOf<String>())

        fun httpClient(): HttpClient {
            @OptIn(io.ktor.utils.io.InternalAPI::class)
            val engine = object : HttpClientEngineBase("fake") {
                override val config: HttpClientEngineConfig = HttpClientEngineConfig()
                override val supportedCapabilities: Set<HttpClientEngineCapability<*>> =
                    setOf(HttpTimeoutCapability)
                override suspend fun execute(data: HttpRequestData): HttpResponseData = handle(data)
            }
            return HttpClient(engine) {
                install(HttpTimeout)
                install(ContentNegotiation) { json(apiJson) }
                install(WebSockets)
            }
        }

        private fun respond(
            data: HttpRequestData,
            status: HttpStatusCode,
            body: ByteArray,
            contentType: String
        ): HttpResponseData = HttpResponseData(
            statusCode = status,
            requestTime = GMTDate(),
            headers = headersOf(HttpHeaders.ContentType, contentType),
            version = HttpProtocolVersion.HTTP_1_1,
            body = ByteReadChannel(body),
            callContext = kotlinx.coroutines.Job(data.executionContext)
        )

        private fun respondJson(data: HttpRequestData, status: HttpStatusCode, json: String) =
            respond(data, status, json.encodeToByteArray(), "application/json")

        private fun requestBody(data: HttpRequestData): ByteArray = when (val body = data.body) {
            is TextContent -> body.text.encodeToByteArray()
            is OutgoingContent.ByteArrayContent -> body.bytes()
            else -> ByteArray(0)
        }

        private fun handle(data: HttpRequestData): HttpResponseData {
            val path = data.url.encodedPath
            val method = data.method
            val body = requestBody(data)
            return try {
                when {
                    path.endsWith("/changes") -> {
                        val after = data.url.parameters["after_cursor"]?.toLongOrNull() ?: 0L
                        val visible = synchronized(changes) {
                            changes.filter { it.cursor > after }.sortedBy { it.cursor }
                        }
                        val latest = synchronized(changes) {
                            changes.maxOfOrNull { it.cursor } ?: after
                        }
                        respondJson(
                            data, HttpStatusCode.OK,
                            apiJson.encodeToString(
                                ChangesResponse(
                                    latestCursor = maxOf(latest, after),
                                    hasMore = false,
                                    changes = visible
                                )
                            )
                        )
                    }
                    path.endsWith("/blobs/missing") -> {
                        val hashes = Regex("[0-9a-f]{64}")
                            .findAll(body.decodeToString()).map { it.value }.distinct().toList()
                        respondJson(
                            data, HttpStatusCode.OK,
                            apiJson.encodeToString(
                                MissingBlobsResponse(hashes.filter { !blobs.containsKey(it) })
                            )
                        )
                    }
                    path.contains("/blobs/") && method == HttpMethod.Put -> {
                        blobs[path.substringAfterLast('/')] = body
                        respondJson(data, HttpStatusCode.OK, "{}")
                    }
                    path.contains("/blobs/") && method == HttpMethod.Get -> {
                        val bytes = blobs[path.substringAfterLast('/')]
                        if (bytes == null) {
                            respondJson(
                                data, HttpStatusCode.NotFound,
                                """{"error":{"code":"not_found","message":"no blob"}}"""
                            )
                        } else {
                            respond(data, HttpStatusCode.OK, bytes, "application/octet-stream")
                        }
                    }
                    path.endsWith("/commits") -> {
                        val text = body.decodeToString()
                        commitBodies.add(text)
                        val mutation = Json.parseToJsonElement(text).jsonObject["mutations"]!!
                            .jsonArray[0].jsonObject
                        val fileId = mutation["file_id"]!!.jsonPrimitive.content
                        val baseRevision = mutation["base_revision"]!!.jsonPrimitive.content.toLong()
                        respondJson(
                            data, HttpStatusCode.OK,
                            apiJson.encodeToString(
                                CommitResponse(
                                    cursor = 100L,
                                    results = listOf(
                                        CommitResultItem(fileId, "ver_commit", baseRevision + 1, "committed")
                                    )
                                )
                            )
                        )
                    }
                    path.endsWith("/sync-token") -> respondJson(
                        data, HttpStatusCode.OK,
                        apiJson.encodeToString(
                            SyncTokenResponse(vaultId, "tok", 60, 60, "ws://127.0.0.1:18080/ws")
                        )
                    )
                    else -> respondJson(
                        data, HttpStatusCode.NotFound,
                        """{"error":{"code":"not_found","message":"unknown route"}}"""
                    )
                }
            } catch (e: Exception) {
                respondJson(
                    data, HttpStatusCode.InternalServerError,
                    """{"error":{"code":"internal","message":"${e.message}"}}"""
                )
            }
        }
    }

    private inner class Fixture {
        val tmp: File = Files.createTempDirectory("rsync-p2-").toFile()
        val root: File = File(tmp, "root").apply { mkdirs() }
        val vaultKey: ByteArray = ByteArray(32) { it.toByte() }
        val subkeys = E2eeEngine.deriveSubkeys(vaultKey)
        val server = FakeServer()
        val db = openSyncDatabase(File(tmp, "db.sqlite").absolutePath)
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val api = ApiClient("http://127.0.0.1:18080", server.httpClient())
        val engine = SyncEngine(
            vaultId, "Test Vault", root, deviceId, api, db, vaultKey,
            onEvent = { events.add(it) }
        )

        fun eventSnapshot(): List<String> = synchronized(events) { events.toList() }

        private fun encryptedMeta(
            fileId: String,
            plainSize: Long,
            plainHashes: List<String>
        ): String = E2eeEngine.encryptMeta(
            subkeys.pathKey, vaultId, fileId,
            EncryptedMetaPlain(
                clientMtimeMs = 1_000L,
                plainSizeBytes = plainSize,
                chunkPlainHashes = plainHashes
            )
        )

        fun remoteUpsert(
            cursor: Long,
            fileId: String,
            path: String,
            content: ByteArray,
            revision: Long = 2L
        ): ChangeItem {
            val encrypted = E2eeEngine.encryptChunk(subkeys.contentKey, vaultId, fileId, 0, content)
            server.blobs[encrypted.ciphertextSha256] = encrypted.wire
            return ChangeItem(
                cursor = cursor,
                op = "upsert",
                fileId = fileId,
                versionId = "ver_remote_$cursor",
                revision = revision,
                encryptedPath = E2eeEngine.encryptPath(subkeys.pathKey, vaultId, fileId, path),
                pathHash = E2eeEngine.pathHash(subkeys.pathMacKey, path),
                encryptedMeta = encryptedMeta(fileId, content.size.toLong(), listOf(encrypted.plainSha256)),
                ciphertextBytes = content.size.toLong() + 41L,
                chunks = listOf(encrypted.ciphertextSha256),
                deletedAt = null,
                updatedAt = 2_000L
            )
        }

        /** Seeds a tracked file; [disk] defaults to the synced content. */
        suspend fun seedState(
            fileId: String,
            path: String,
            synced: ByteArray,
            disk: ByteArray? = synced,
            withBaseSnapshot: Boolean = false
        ) {
            val file = File(root, path.replace('/', File.separatorChar))
            if (disk != null) {
                file.parentFile?.mkdirs()
                file.writeBytes(disk)
            }
            val chunk = E2eeEngine.encryptChunk(subkeys.contentKey, vaultId, fileId, 0, synced)
            db.syncDao().upsertState(
                LocalSyncState(
                    fileId = fileId,
                    vaultId = vaultId,
                    path = path,
                    revision = 1L,
                    versionId = "ver_1",
                    encryptedPath = E2eeEngine.encryptPath(subkeys.pathKey, vaultId, fileId, path),
                    encryptedMeta = encryptedMeta(fileId, synced.size.toLong(), listOf(chunk.plainSha256)),
                    ciphertextBytes = synced.size.toLong() + 41L,
                    localMtimeMs = if (file.exists()) file.lastModified() else 0L,
                    localSizeBytes = synced.size.toLong(),
                    wholePlainSha256 = Digest.sha256Hex(synced),
                    chunksJson = encodeChunks(listOf(ChunkRef(chunk.ciphertextSha256, chunk.plainSha256))),
                    isDeleted = false,
                    baseContentEncrypted = if (withBaseSnapshot) {
                        E2eeEngine.encryptBaseSnapshot(subkeys.contentKey, vaultId, fileId, synced)
                    } else {
                        null
                    },
                    updatedAt = 1L
                )
            )
        }

        fun awaitCondition(timeoutMs: Long = 15_000, condition: () -> Boolean): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return true
                Thread.sleep(50)
            }
            return condition()
        }

        fun close() {
            engine.stop()
            api.close()
        }
    }

    private fun runFixture(block: suspend Fixture.() -> Unit) = runBlocking {
        E2eeEngine.ensureInitialized()
        val fixture = Fixture()
        try {
            fixture.block()
        } finally {
            fixture.close()
        }
    }

    // --- ① strict UTF-8 + LCS trimming -------------------------------------

    @Test
    fun strictUtf8RejectsGbkAndLatin1() {
        val gbk = "中文内容\n第二行\n".toByteArray(charset("GBK"))
        assertNull(ThreeWayMerge.decodeUtf8Strict(gbk))
        assertFalse(ThreeWayMerge.isProbablyText(gbk))
        val latin1 = byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte(), 0x0A) // café in Latin-1
        assertNull(ThreeWayMerge.decodeUtf8Strict(latin1))
        assertEquals("café\n", ThreeWayMerge.decodeUtf8Strict("café\n".encodeToByteArray()))
        assertNull(ThreeWayMerge.decodeUtf8Strict(byteArrayOf(0x61, 0x00, 0x62)))
    }

    @Test
    fun mergeTrimsCommonAffixesForLargeFiles() {
        val lines = (1..100_000).map { "line $it\n" }
        val base = lines.joinToString("")
        val local = "LOCAL EDIT\n" + lines.drop(1).joinToString("")
        val remote = lines.dropLast(1).joinToString("") + "REMOTE EDIT\n"
        val merged = ThreeWayMerge.merge(base, local, remote)
        assertTrue(merged != null && merged.startsWith("LOCAL EDIT\n") && merged.endsWith("REMOTE EDIT\n"))
    }

    @Test
    fun gbkConflictGoesToConflictCopyByteForByte() = runFixture {
        val base = "第一行\n第二行\n第三行\n".toByteArray(charset("GBK"))
        val local = "本地改第一行\n第二行\n第三行\n".toByteArray(charset("GBK"))
        val remote = "第一行\n第二行\n远端改第三行\n".toByteArray(charset("GBK"))
        seedState("file_gbk", "note.txt", synced = base, disk = local, withBaseSnapshot = true)
        server.changes.add(remoteUpsert(1L, "file_gbk", "note.txt", remote))
        engine.start()
        // Remote wins the original path; local GBK bytes are preserved
        // exactly in a conflict copy (no U+FFFD corruption, no merge).
        assertTrue(File(root, "note.txt").readBytes().contentEquals(remote))
        val conflict = root.listFiles()?.firstOrNull { it.name.contains(".conflict-") }
        assertTrue(conflict != null, "conflict copy exists; events=${eventSnapshot()}")
        assertTrue(conflict.readBytes().contentEquals(local))
        assertFalse(eventSnapshot().any { it.startsWith("merged:") })
    }

    @Test
    fun baseSnapshotKeptAboveOld512kCap() = runFixture {
        val content = ("x".repeat(100) + "\n").repeat(7_000) // ~707 KB text
        File(root, "big.txt").writeText(content)
        engine.start()
        val state = db.syncDao().stateForPath(vaultId, "big.txt")
        assertTrue(state != null && state.baseContentEncrypted != null,
            "base snapshot stored for >512KiB text; events=${eventSnapshot()}")
    }

    // --- ② directory delete / move-out --------------------------------------

    @Test
    fun deletingDirectoryPropagatesFileLevelDeletes() = runFixture {
        seedState("file_a", "dir/a.txt", "a".encodeToByteArray())
        seedState("file_b", "dir/sub/b.txt", "b".encodeToByteArray())
        seedState("file_c", "keep.txt", "c".encodeToByteArray())
        engine.start()
        // Move the whole directory out of the root: watcher reports the
        // directory path only; engine must delete each tracked file.
        val moved = File(tmp, "moved-out")
        assertTrue(File(root, "dir").renameTo(moved))
        val ok = awaitCondition {
            val summaries = runBlocking { db.syncDao().stateSummariesForVault(vaultId) }
            summaries.filter { it.path.startsWith("dir/") }.all { it.isDeleted } &&
                summaries.any { it.path == "keep.txt" && !it.isDeleted }
        }
        assertTrue(ok, "dir files deleted, keep.txt untouched; events=${eventSnapshot()}")
        val deleteCommits = synchronized(server.commitBodies) {
            server.commitBodies.count { it.contains("\"op\":\"delete\"") || it.contains("delete") }
        }
        assertTrue(deleteCommits >= 2, "two file-level delete commits, got $deleteCommits")
    }

    // --- ⑥ start/stop guards -------------------------------------------------

    @Test
    fun doubleStartIsNoOpAndStartAfterStopThrows() = runFixture {
        engine.start()
        engine.start()
        assertEquals(1, eventSnapshot().count { it.startsWith("started:") })
        assertTrue(eventSnapshot().any { it.startsWith("already_started:") })
        engine.stop()
        engine.stop() // idempotent
        assertFailsWith<IllegalStateException> {
            runBlocking { engine.start() }
        }
    }

    // --- ⑤ symlink / case / NFD ----------------------------------------------

    @Test
    fun symlinkedFileIsNotUploaded() = runFixture {
        val outside = File(tmp, "outside.txt").apply { writeText("secret") }
        Files.createSymbolicLink(File(root, "link.txt").toPath(), outside.toPath())
        File(root, "real.txt").writeText("real")
        engine.start()
        assertTrue(eventSnapshot().any { it == "uploaded:real.txt" }, "events=${eventSnapshot()}")
        assertFalse(eventSnapshot().any { it == "uploaded:link.txt" })
        assertNull(db.syncDao().stateForPath(vaultId, "link.txt"))
    }

    @Test
    fun caseVariantOfTrackedPathIsNotUploaded() = runFixture {
        // Two sibling files differing only by case cannot coexist on
        // case-insensitive filesystems (Windows NTFS, default macOS APFS).
        org.junit.Assume.assumeTrue("Requires case-sensitive filesystem", isCaseSensitiveDir(root))
        seedState("file_foo", "Foo.txt", "upper".encodeToByteArray())
        File(root, "foo.txt").writeText("lower")
        engine.start()
        assertTrue(
            eventSnapshot().any { it.startsWith("path_case_collision:") },
            "collision reported; events=${eventSnapshot()}"
        )
        assertNull(db.syncDao().stateForPath(vaultId, "foo.txt"))
        assertEquals("upper", File(root, "Foo.txt").readText())
    }

    private fun isCaseSensitiveDir(dir: File): Boolean {
        val probeLower = File(dir, ".case-probe-${System.nanoTime()}")
        probeLower.writeText("1")
        return try {
            !File(dir, probeLower.name.uppercase()).exists()
        } finally {
            probeLower.delete()
        }
    }

    @Test
    fun nfdFileNameIsCanonicalisedAndUploaded() = runFixture {
        val nfdName = "cafe\u0301.txt" // e + combining acute
        val nfcName = "caf\u00E9.txt"
        File(root, nfdName).writeText("coffee")
        engine.start()
        assertTrue(File(root, nfcName).isFile, "renamed to NFC; events=${eventSnapshot()}")
        assertTrue(eventSnapshot().any { it == "uploaded:$nfcName" }, "events=${eventSnapshot()}")
        assertTrue(db.syncDao().stateForPath(vaultId, nfcName) != null)
    }

    // --- ④ projection query ----------------------------------------------------

    @Test
    fun stateSummariesProjectionReturnsPaths() = runFixture {
        seedState("file_a", "a.txt", "a".encodeToByteArray(), withBaseSnapshot = true)
        seedState("file_b", "dir/b.txt", "b".encodeToByteArray())
        val summaries = db.syncDao().stateSummariesForVault(vaultId)
        assertEquals(setOf("a.txt", "dir/b.txt"), summaries.map { it.path }.toSet())
        assertTrue(summaries.none { it.isDeleted })
        val variants = db.syncDao().caseVariantStates(vaultId, "A.TXT")
        assertEquals(listOf("a.txt"), variants.map { it.path })
    }

    // --- ⑤ manual forceFullResync ---------------------------------------------

    @Test
    fun forceFullResyncReplaysMissedRemoteChange() = runFixture {
        // Server has cursor 1 (missed) and cursor 10 (already synced at local cursor 10).
        // Incremental pull asks after_cursor=10 and sees nothing; manual forceFullResync
        // replays from cursor 0 and recovers the missed file.
        seedState("file_a", "a.txt", "a".encodeToByteArray())
        db.syncDao().upsertCursor(com.rsync.shared.db.VaultCursor(vaultId, lastCursor = 10L))
        server.changes.add(remoteUpsert(1L, "file_missed", "recovered.txt", "from-resync".encodeToByteArray()))
        server.changes.add(remoteUpsert(10L, "file_a", "a.txt", "a".encodeToByteArray()))
        engine.start()
        assertFalse(File(root, "recovered.txt").exists(), "incremental pull should not see cursor 1; events=${eventSnapshot()}")

        val ok = engine.forceFullResync()
        assertTrue(ok, "forceFullResync succeeded; events=${eventSnapshot()}")
        assertEquals("from-resync", File(root, "recovered.txt").readText())
        assertTrue(eventSnapshot().any { it.startsWith("full_resync_started:manual") })
    }
}
