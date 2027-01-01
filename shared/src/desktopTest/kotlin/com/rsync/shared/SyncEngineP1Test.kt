package com.rsync.shared

import com.rsync.shared.crypto.Digest
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.EncryptedMetaPlain
import com.rsync.shared.db.ChunkRef
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.encodeChunks
import com.rsync.shared.db.openSyncDatabase
import com.rsync.shared.network.ApiClient
import com.rsync.shared.platform.FolderWatcher
import com.rsync.shared.platform.WsReconnectPolicy
import com.rsync.shared.protocol.ChangeItem
import com.rsync.shared.protocol.ChangesResponse
import com.rsync.shared.protocol.CommitResponse
import com.rsync.shared.protocol.CommitResultItem
import com.rsync.shared.protocol.MissingBlobsResponse
import com.rsync.shared.protocol.SyncTokenResponse
import com.rsync.shared.sync.SyncEngine
import com.rsync.shared.sync.validateDownloadMeta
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P1 regression tests: download integrity closure, pull poison-change
 * isolation, startup-scan mtime/size fast path, hasMore-with-empty-page
 * cursor handling, multi-chunk streaming up/download, unique-path state
 * takeover, and the pure WS reconnect/reauth policy.
 */
class SyncEngineP1Test {

    private val vaultId = "vlt_test"
    private val deviceId = "dev_test"

    /**
     * In-memory fake of the sync REST API. A real loopback HttpServer is
     * not usable in every CI sandbox (Java TCP may be proxied), so the
     * ApiClient is given an HttpClient backed by this fake engine; the
     * engine, Room DB and E2EE crypto under test are the real ones.
     */
    private inner class FakeServer {
        val changes = Collections.synchronizedList(mutableListOf<ChangeItem>())
        val blobs = ConcurrentHashMap<String, ByteArray>()
        val commitBodies = Collections.synchronizedList(mutableListOf<String>())

        @Volatile var forceHasMoreEmptyLatest: Long? = null
        @Volatile var commitCursor: Long = 100L

        fun stop() {}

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
                        val forcedLatest = forceHasMoreEmptyLatest
                        if (forcedLatest != null) {
                            respondJson(
                                data, HttpStatusCode.OK,
                                apiJson.encodeToString(
                                    ChangesResponse(
                                        latestCursor = forcedLatest,
                                        hasMore = true,
                                        changes = emptyList()
                                    )
                                )
                            )
                        } else {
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
                                    cursor = commitCursor,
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
        val tmp: File = Files.createTempDirectory("rsync-p1-").toFile()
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

        /** Remote upsert with correctly encrypted chunks for [content] (any size). */
        fun remoteUpsert(
            cursor: Long,
            fileId: String,
            path: String,
            content: ByteArray,
            revision: Long = 1L,
            plainHashesOverride: List<String>? = null,
            plainSizeOverride: Long? = null
        ): ChangeItem {
            val plainChunks = mutableListOf<ByteArray>()
            var offset = 0
            while (offset < content.size) {
                val end = minOf(offset + E2eeEngine.CHUNK_SIZE, content.size)
                plainChunks.add(content.copyOfRange(offset, end))
                offset = end
            }
            val encrypted = plainChunks.mapIndexed { index, chunk ->
                E2eeEngine.encryptChunk(subkeys.contentKey, vaultId, fileId, index, chunk)
            }
            for (chunk in encrypted) server.blobs[chunk.ciphertextSha256] = chunk.wire
            return ChangeItem(
                cursor = cursor,
                op = "upsert",
                fileId = fileId,
                versionId = "ver_remote_$cursor",
                revision = revision,
                encryptedPath = E2eeEngine.encryptPath(subkeys.pathKey, vaultId, fileId, path),
                pathHash = E2eeEngine.pathHash(subkeys.pathMacKey, path),
                encryptedMeta = encryptedMeta(
                    fileId,
                    plainSizeOverride ?: content.size.toLong(),
                    plainHashesOverride ?: encrypted.map { it.plainSha256 }
                ),
                ciphertextBytes = content.size.toLong() + 41L * encrypted.size,
                chunks = encrypted.map { it.ciphertextSha256 },
                deletedAt = null,
                updatedAt = 2_000L
            )
        }

        suspend fun seedState(
            fileId: String,
            path: String,
            synced: ByteArray,
            disk: ByteArray? = synced,
            revision: Long = 1L,
            isDeleted: Boolean = false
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
                    revision = revision,
                    versionId = "ver_1",
                    encryptedPath = E2eeEngine.encryptPath(subkeys.pathKey, vaultId, fileId, path),
                    encryptedMeta = encryptedMeta(fileId, synced.size.toLong(), listOf(chunk.plainSha256)),
                    ciphertextBytes = synced.size.toLong() + 41L,
                    localMtimeMs = if (file.exists()) file.lastModified() else 0L,
                    localSizeBytes = synced.size.toLong(),
                    wholePlainSha256 = Digest.sha256Hex(synced),
                    chunksJson = encodeChunks(listOf(ChunkRef(chunk.ciphertextSha256, chunk.plainSha256))),
                    isDeleted = isDeleted,
                    updatedAt = 1L
                )
            )
        }

        fun close() {
            engine.stop()
            api.close()
            server.stop()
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

    // --- ③ poison change isolation -------------------------------------------

    @Test
    fun poisonChangeIsSkippedAndLaterChangesStillApply() = runFixture {
        // Cursor 1: blob decrypts fine but the meta plaintext hash does
        // not match the content -> integrity rejection.
        server.changes.add(
            remoteUpsert(
                1L, "fil_bad", "bad.txt", "corrupt\n".encodeToByteArray(),
                plainHashesOverride = listOf("0".repeat(64))
            )
        )
        server.changes.add(
            remoteUpsert(2L, "fil_good", "good.txt", "healthy\n".encodeToByteArray())
        )
        engine.start()
        assertFalse(File(root, "bad.txt").exists(), "poison change not written; events=${eventSnapshot()}")
        assertNull(db.syncDao().stateFor("fil_bad"), "poison change records no state")
        assertEquals("healthy\n", File(root, "good.txt").readText(), "later change applied")
        assertEquals(2L, db.syncDao().cursorFor(vaultId)?.lastCursor, "cursor advanced past poison")
        assertTrue(
            eventSnapshot().any { it.startsWith("change_skipped:cursor=1:fileId=fil_bad") },
            "skip is visible: ${eventSnapshot()}"
        )
    }

    @Test
    fun hasMoreWithEmptyPageDoesNotAdvanceCursor() = runFixture {
        server.forceHasMoreEmptyLatest = 99L
        engine.start()
        val cursor = db.syncDao().cursorFor(vaultId)?.lastCursor ?: 0L
        assertEquals(0L, cursor, "cursor must not jump to latestCursor on an empty hasMore page")
        assertTrue(
            eventSnapshot().any { it.startsWith("pull_empty_page_has_more") },
            "event emitted: ${eventSnapshot()}"
        )
    }

    // --- ② download integrity closure -----------------------------------------

    @Test
    fun validateDownloadMetaRejectsInconsistentMeta() = runBlocking {
        E2eeEngine.ensureInitialized()
        val fixture = Fixture()
        try {
            val content = "hello\n".encodeToByteArray()
            val good = fixture.remoteUpsert(1L, "fil_a", "a.txt", content)
            val subkeys = fixture.subkeys
            fun meta(size: Long, hashes: List<String>) =
                EncryptedMetaPlain(clientMtimeMs = 0L, plainSizeBytes = size, chunkPlainHashes = hashes)
            val hash = Digest.sha256Hex(content)

            // Baseline passes.
            validateDownloadMeta(good, meta(content.size.toLong(), listOf(hash)))
            // chunks != chunkPlainHashes count.
            assertFailsWith<IllegalStateException> {
                validateDownloadMeta(good, meta(content.size.toLong(), emptyList()))
            }
            // plainSize implies more chunks than listed.
            assertFailsWith<IllegalStateException> {
                validateDownloadMeta(
                    good,
                    meta(E2eeEngine.CHUNK_SIZE.toLong() + 1, listOf(hash))
                )
            }
            // Blank plaintext hash is not optional.
            assertFailsWith<IllegalStateException> {
                validateDownloadMeta(good, meta(content.size.toLong(), listOf("")))
            }
            // Empty file must have zero chunks.
            val empty = fixture.remoteUpsert(2L, "fil_e", "e.txt", ByteArray(0))
            validateDownloadMeta(empty, meta(0L, emptyList()))
            assertFailsWith<IllegalStateException> {
                validateDownloadMeta(empty, meta(1L, emptyList()))
            }
            assertTrue(subkeys.contentKey.isNotEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun multiChunkRemoteDownloadStreamsAndVerifies() = runFixture {
        val content = ByteArray(E2eeEngine.CHUNK_SIZE * 2 + 12345) { (it % 251).toByte() }
        server.changes.add(remoteUpsert(1L, "fil_big", "big.bin", content))
        engine.start()
        val downloaded = File(root, "big.bin")
        assertTrue(downloaded.isFile, "downloaded; events=${eventSnapshot()}")
        assertEquals(content.size.toLong(), downloaded.length())
        assertEquals(Digest.sha256Hex(content), Digest.sha256Hex(downloaded.readBytes()))
        assertEquals(
            Digest.sha256Hex(content),
            db.syncDao().stateFor("fil_big")?.wholePlainSha256
        )
        assertTrue(server.commitBodies.isEmpty(), "no re-upload of downloaded file")
    }

    @Test
    fun multiChunkLocalUploadStreams() = runFixture {
        val content = ByteArray(E2eeEngine.CHUNK_SIZE * 2 + 999) { (it % 241).toByte() }
        File(root, "up.bin").writeBytes(content)
        engine.start()
        assertEquals(1, server.commitBodies.size, "one commit; events=${eventSnapshot()}")
        assertEquals(3, server.blobs.size, "three chunk blobs uploaded")
        val state = db.syncDao().stateForPath(vaultId, "up.bin")
        assertEquals(Digest.sha256Hex(content), state?.wholePlainSha256)
        assertEquals(content.size.toLong(), state?.localSizeBytes)
    }

    // --- ② startup scan fast path ----------------------------------------------

    @Test
    fun scanFastPathSkipsHashingWhenMtimeAndSizeMatch() = runFixture {
        val synced = "AAAAAAAA\n".encodeToByteArray()
        seedState("fil_a", "a.txt", synced)
        val file = File(root, "a.txt")
        val recordedMtime = db.syncDao().stateFor("fil_a")!!.localMtimeMs
        // Same size, different content, mtime restored: only a hash could
        // tell. The fast path must not hash, hence must not upload.
        file.writeBytes("BBBBBBBB\n".encodeToByteArray())
        assertTrue(file.setLastModified(recordedMtime))
        engine.start()
        assertTrue(
            server.commitBodies.isEmpty(),
            "fast path uploaded nothing; commits=${server.commitBodies} events=${eventSnapshot()}"
        )
    }

    @Test
    fun scanUploadsWhenMtimeDiffers() = runFixture {
        val synced = "AAAAAAAA\n".encodeToByteArray()
        seedState("fil_a", "a.txt", synced)
        val file = File(root, "a.txt")
        file.writeBytes("BBBBBBBB\n".encodeToByteArray())
        assertTrue(file.setLastModified(System.currentTimeMillis() + 60_000))
        engine.start()
        assertEquals(1, server.commitBodies.size, "changed file uploaded; events=${eventSnapshot()}")
    }

    // --- ⑤ unique (vaultId, path) takeover --------------------------------------

    @Test
    fun remoteFileReplacingTombstoneAtSamePathDoesNotTripUniqueIndex() = runFixture {
        seedState(
            "fil_old", "a.txt", "old\n".encodeToByteArray(),
            disk = null, revision = 3L, isDeleted = true
        )
        server.changes.add(remoteUpsert(1L, "fil_new", "a.txt", "new\n".encodeToByteArray()))
        engine.start()
        assertEquals("new\n", File(root, "a.txt").readText(), "events=${eventSnapshot()}")
        val statesAtPath = db.syncDao().statesForVault(vaultId).filter { it.path == "a.txt" }
        assertEquals(1, statesAtPath.size, "exactly one state per path: $statesAtPath")
        assertEquals("fil_new", statesAtPath[0].fileId)
    }

    // --- ① WS reconnect / reauth policy ------------------------------------------

    @Test
    fun wsBackoffGrowsCapsAndNeverHotLoops() {
        // jitterFraction 0.5 => factor 1.0
        assertEquals(1_000L, WsReconnectPolicy.backoffDelayMs(1, 0.5))
        assertEquals(2_000L, WsReconnectPolicy.backoffDelayMs(2, 0.5))
        assertEquals(4_000L, WsReconnectPolicy.backoffDelayMs(3, 0.5))
        assertEquals(30_000L, WsReconnectPolicy.backoffDelayMs(10, 0.5))
        // Even minimum jitter keeps a meaningful floor.
        assertTrue(WsReconnectPolicy.backoffDelayMs(1, 0.0) >= 500L)
        // Hello-then-drop counts towards backoff; only a long healthy
        // connection resets, and only to the minimum attempt.
        assertEquals(1, WsReconnectPolicy.nextAttempt(0, healthyMs = 0))
        assertEquals(3, WsReconnectPolicy.nextAttempt(2, healthyMs = 5_000))
        assertEquals(1, WsReconnectPolicy.nextAttempt(7, healthyMs = 10 * 60_000))
    }

    @Test
    fun wsReauthDelayFollowsServerExpiry() {
        // Server-provided reauthenticateAfterMs is authoritative
        // (840s default = (900-60)*1000); the sync token's 120s
        // expiresIn is handshake validity only and must not shorten
        // this to the old ~108s.
        assertEquals(840_000L, WsReconnectPolicy.reauthDelayMs(840_000L, 900))
        assertEquals(840_000L, WsReconnectPolicy.reauthDelayMs(null, 900))
        // Explicit server value wins over the socket window fallback.
        assertEquals(120_000L, WsReconnectPolicy.reauthDelayMs(120_000L, 900))
        // Short socket window: reauth halfway, never immediately.
        assertEquals(30_000L, WsReconnectPolicy.reauthDelayMs(null, 60))
        assertEquals(840_000L, WsReconnectPolicy.reauthDelayMs(0L, 900))
        // Missing values fall back to the historical default.
        assertEquals(840_000L, WsReconnectPolicy.reauthDelayMs(null, 0))
        assertEquals(840_000L, WsReconnectPolicy.reauthDelayMs(-1L, -5))
        // hello_ack cursor differing from local (either direction)
        // triggers a pull; equal / absent does not.
        assertTrue(WsReconnectPolicy.helloAckNeedsPull(483L, 480L))
        assertTrue(WsReconnectPolicy.helloAckNeedsPull(10L, 480L))
        assertFalse(WsReconnectPolicy.helloAckNeedsPull(480L, 480L))
        assertFalse(WsReconnectPolicy.helloAckNeedsPull(null, 480L))
    }

    // --- ④ FolderWatcher delivery -------------------------------------------------

    @Test
    fun folderWatcherDeliversChangesWithoutReconcile() {
        val tmp = Files.createTempDirectory("rsync-watch-").toFile()
        val received = Collections.synchronizedList(mutableListOf<Set<String>>())
        val latch = CountDownLatch(1)
        // Reconcile effectively disabled: delivery must come from
        // WatchService events through the single emit thread.
        val watcher = FolderWatcher(tmp, debounceMs = 100, reconcileIntervalMs = 600_000) { paths ->
            received.add(paths)
            latch.countDown()
        }
        watcher.start()
        try {
            Thread.sleep(300) // let registration complete
            File(tmp, "note.txt").writeText("hello")
            assertTrue(latch.await(10, TimeUnit.SECONDS), "change delivered; received=$received")
            assertTrue(
                synchronized(received) { received.any { "note.txt" in it } },
                "note.txt reported: $received"
            )
        } finally {
            watcher.stop()
        }
    }
}
