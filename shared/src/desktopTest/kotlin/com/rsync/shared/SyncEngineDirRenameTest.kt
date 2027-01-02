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
import com.rsync.shared.sync.AppearedFile
import com.rsync.shared.sync.DisappearedFile
import com.rsync.shared.sync.SyncEngine
import com.rsync.shared.sync.detectDirectoryRenames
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Directory-rename fileId preservation: local rename (watcher batch
 * and startup scan) commits per-file renames (upsert, same fileId,
 * new path, previous chunks) instead of delete + create. Partial or
 * ambiguous correspondence falls back per file. The fake server
 * mirrors SyncEngineP2Test's in-memory REST fake; commits do not
 * echo back as changes.
 */
class SyncEngineDirRenameTest {

    private val vaultId = "vlt_test"
    private val deviceId = "dev_test"

    private inner class FakeServer {
        val changes = Collections.synchronizedList(mutableListOf<ChangeItem>())
        val blobs = ConcurrentHashMap<String, ByteArray>()
        val commitBodies = Collections.synchronizedList(mutableListOf<String>())
        val blobPuts = AtomicInteger(0)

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
                        blobPuts.incrementAndGet()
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

        fun commits(): List<String> = synchronized(commitBodies) { commitBodies.toList() }

        fun deleteCommitCount(): Int = commits().count { it.contains("\"op\":\"delete\"") }
    }

    private inner class Fixture {
        val tmp: File = Files.createTempDirectory("rsync-dirrename-").toFile()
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

        /** Seeds a tracked file with its synced content on disk. */
        suspend fun seedState(fileId: String, path: String, content: ByteArray) {
            val file = File(root, path.replace('/', File.separatorChar))
            file.parentFile?.mkdirs()
            file.writeBytes(content)
            val chunk = E2eeEngine.encryptChunk(subkeys.contentKey, vaultId, fileId, 0, content)
            server.blobs[chunk.ciphertextSha256] = chunk.wire
            db.syncDao().upsertState(
                LocalSyncState(
                    fileId = fileId,
                    vaultId = vaultId,
                    path = path,
                    revision = 1L,
                    versionId = "ver_1",
                    encryptedPath = E2eeEngine.encryptPath(subkeys.pathKey, vaultId, fileId, path),
                    encryptedMeta = encryptedMeta(
                        fileId, content.size.toLong(), listOf(chunk.plainSha256)
                    ),
                    ciphertextBytes = content.size.toLong() + 41L,
                    localMtimeMs = file.lastModified(),
                    localSizeBytes = content.size.toLong(),
                    wholePlainSha256 = Digest.sha256Hex(content),
                    chunksJson = encodeChunks(
                        listOf(ChunkRef(chunk.ciphertextSha256, chunk.plainSha256))
                    ),
                    isDeleted = false,
                    baseContentEncrypted = null,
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

    private fun bytes(text: String): ByteArray = text.encodeToByteArray()

    // --- scan path (renamed while the app was closed) ---------------------

    @Test
    fun scanDirectoryRenamePreservesFileIds() = runFixture {
        seedState("file_a", "dir/a.txt", bytes("alpha"))
        seedState("file_b", "dir/sub/b.txt", bytes("beta"))
        seedState("file_keep", "keep.txt", bytes("keep"))
        assertTrue(File(root, "dir").renameTo(File(root, "renamed")))
        engine.start()

        val a = db.syncDao().stateForPath(vaultId, "renamed/a.txt")
        val b = db.syncDao().stateForPath(vaultId, "renamed/sub/b.txt")
        assertEquals("file_a", a?.fileId, "events=${eventSnapshot()}")
        assertEquals("file_b", b?.fileId, "events=${eventSnapshot()}")
        assertEquals(2L, a?.revision)
        assertEquals(2L, b?.revision)
        assertFalse(a!!.isDeleted)
        assertEquals("file_keep", db.syncDao().stateForPath(vaultId, "keep.txt")?.fileId)
        assertEquals(1L, db.syncDao().stateForPath(vaultId, "keep.txt")?.revision)
        // Pure rename: upsert commits with the same fileIds and the
        // previous chunks, no deletes, no blob re-uploads.
        assertEquals(0, server.deleteCommitCount(), "commits=${server.commits()}")
        assertEquals(0, server.blobPuts.get(), "unchanged content is not re-uploaded")
        assertEquals(2, server.commits().size, "one rename commit per file: ${server.commits()}")
        assertTrue(server.commits().all { it.contains("\"op\":\"upsert\"") })
        assertTrue(server.commits().any { it.contains("\"file_id\":\"file_a\"") })
        assertTrue(
            eventSnapshot().any { it == "directory_renamed:dir -> renamed:files=2" },
            "events=${eventSnapshot()}"
        )
    }

    @Test
    fun scanRenamePlusContentModificationPreservesFileIds() = runFixture {
        seedState("file_a", "dir/a.txt", bytes("alpha"))
        seedState("file_b", "dir/b.txt", bytes("beta"))
        seedState("file_c", "dir/c.txt", bytes("gamma"))
        assertTrue(File(root, "dir").renameTo(File(root, "renamed")))
        // Edited after the rename, before the next sync.
        File(root, "renamed/c.txt").writeBytes(bytes("gamma edited, longer"))
        engine.start()

        assertEquals("file_a", db.syncDao().stateForPath(vaultId, "renamed/a.txt")?.fileId)
        assertEquals("file_b", db.syncDao().stateForPath(vaultId, "renamed/b.txt")?.fileId)
        val c = db.syncDao().stateForPath(vaultId, "renamed/c.txt")
        assertEquals("file_c", c?.fileId, "edited file keeps its fileId; events=${eventSnapshot()}")
        assertEquals(
            Digest.sha256Hex(bytes("gamma edited, longer")), c?.wholePlainSha256,
            "edited content was uploaded under the same fileId"
        )
        assertEquals(0, server.deleteCommitCount(), "commits=${server.commits()}")
        assertEquals(1, server.blobPuts.get(), "only the edited chunk is uploaded")
    }

    @Test
    fun scanPartialCorrespondenceFallsBackPerFile() = runFixture {
        seedState("file_a", "dir/a.txt", bytes("alpha"))
        seedState("file_b", "dir/b.txt", bytes("beta"))
        seedState("file_c", "dir/c.txt", bytes("gamma"))
        assertTrue(File(root, "dir").renameTo(File(root, "renamed")))
        // b.txt deleted around the rename; d.txt newly added.
        assertTrue(File(root, "renamed/b.txt").delete())
        File(root, "renamed/d.txt").writeBytes(bytes("delta"))
        engine.start()

        assertEquals("file_a", db.syncDao().stateForPath(vaultId, "renamed/a.txt")?.fileId)
        assertEquals("file_c", db.syncDao().stateForPath(vaultId, "renamed/c.txt")?.fileId)
        val b = db.syncDao().stateFor("file_b")
        assertTrue(b != null && b.isDeleted, "missing counterpart is deleted; events=${eventSnapshot()}")
        val d = db.syncDao().stateForPath(vaultId, "renamed/d.txt")
        assertTrue(d != null && !d.isDeleted, "extra file is uploaded")
        assertNotEquals("file_b", d.fileId)
        assertEquals(1, server.deleteCommitCount(), "commits=${server.commits()}")
    }

    @Test
    fun scanNoAnchorFallsBackToDeleteAndCreate() = runFixture {
        seedState("file_a", "dir/a.txt", bytes("alpha"))
        seedState("file_b", "dir/b.txt", bytes("beta"))
        assertTrue(File(root, "dir").renameTo(File(root, "renamed")))
        // The only surviving counterpart changed content and the other
        // file vanished: nothing hash-anchors the prefix, so the
        // engine must not guess a mapping.
        File(root, "renamed/a.txt").writeBytes(bytes("completely different"))
        assertTrue(File(root, "renamed/b.txt").delete())
        engine.start()

        val a = db.syncDao().stateForPath(vaultId, "renamed/a.txt")
        assertTrue(a != null && !a.isDeleted, "content still syncs; events=${eventSnapshot()}")
        assertNotEquals("file_a", a.fileId, "no anchor: new fileId, not a guessed rename")
        assertTrue(db.syncDao().stateFor("file_a")!!.isDeleted)
        assertTrue(db.syncDao().stateFor("file_b")!!.isDeleted)
        assertEquals(2, server.deleteCommitCount(), "commits=${server.commits()}")
        assertFalse(eventSnapshot().any { it.startsWith("directory_renamed:") })
    }

    @Test
    fun scanNestedSubdirectoryRenameOnly() = runFixture {
        seedState("file_a", "dir/a.txt", bytes("alpha"))
        seedState("file_b", "dir/sub/deep/b.txt", bytes("beta"))
        assertTrue(File(root, "dir/sub").renameTo(File(root, "dir/sub2")))
        engine.start()

        assertEquals(
            "file_b", db.syncDao().stateForPath(vaultId, "dir/sub2/deep/b.txt")?.fileId,
            "events=${eventSnapshot()}"
        )
        val a = db.syncDao().stateForPath(vaultId, "dir/a.txt")
        assertEquals("file_a", a?.fileId)
        assertEquals(1L, a?.revision, "sibling outside the renamed prefix is untouched")
        assertEquals(0, server.deleteCommitCount(), "commits=${server.commits()}")
        assertTrue(
            eventSnapshot().any { it == "directory_renamed:dir/sub -> dir/sub2:files=1" },
            "events=${eventSnapshot()}"
        )
    }

    @Test
    fun scanAmbiguousIdenticalDirectoriesFallBack() = runFixture {
        // Two directories with identical contents vanish and one
        // appears: which fileId it inherits is unknowable, so neither
        // is mapped.
        seedState("file_1", "old1/a.txt", bytes("same"))
        seedState("file_2", "old2/a.txt", bytes("same"))
        assertTrue(File(root, "old1").deleteRecursively())
        assertTrue(File(root, "old2").deleteRecursively())
        File(root, "new").mkdirs()
        File(root, "new/a.txt").writeBytes(bytes("same"))
        engine.start()

        val a = db.syncDao().stateForPath(vaultId, "new/a.txt")
        assertTrue(a != null && !a.isDeleted, "events=${eventSnapshot()}")
        assertNotEquals("file_1", a.fileId)
        assertNotEquals("file_2", a.fileId)
        assertTrue(db.syncDao().stateFor("file_1")!!.isDeleted)
        assertTrue(db.syncDao().stateFor("file_2")!!.isDeleted)
        assertFalse(eventSnapshot().any { it.startsWith("directory_renamed:") })
    }

    // --- watcher path (renamed while running) ------------------------------

    @Test
    fun watcherDirectoryRenamePreservesFileIds() = runFixture {
        seedState("file_a", "dir/a.txt", bytes("alpha"))
        seedState("file_b", "dir/sub/b.txt", bytes("beta"))
        seedState("file_keep", "keep.txt", bytes("keep"))
        engine.start()
        assertTrue(File(root, "dir").renameTo(File(root, "renamed")))

        val ok = awaitCondition {
            runBlocking {
                db.syncDao().stateForPath(vaultId, "renamed/a.txt")?.fileId == "file_a" &&
                    db.syncDao().stateForPath(vaultId, "renamed/sub/b.txt")?.fileId == "file_b"
            }
        }
        assertTrue(ok, "renamed states keep fileIds; events=${eventSnapshot()}")
        // Poll briefly for any erroneous delete/create follow-up instead of a long blind sleep.
        val strayDelete = awaitCondition(timeoutMs = 350) {
            server.deleteCommitCount() > 0 || runBlocking {
                db.syncDao().stateSummariesForVault(vaultId).any { it.isDeleted }
            }
        }
        assertFalse(strayDelete, "unexpected tombstone or delete commit after rename")
        val summaries = db.syncDao().stateSummariesForVault(vaultId)
        assertTrue(summaries.none { it.isDeleted }, "no tombstones: $summaries")
        assertEquals(0, server.deleteCommitCount(), "commits=${server.commits()}")
        assertEquals(0, server.blobPuts.get(), "unchanged content is not re-uploaded")
        assertEquals("file_keep", db.syncDao().stateForPath(vaultId, "keep.txt")?.fileId)
    }

    // --- matcher unit tests -------------------------------------------------

    private fun gone(path: String, hash: String, size: Long = 4L) =
        DisappearedFile(path, "id_$path", hash, size)

    private fun appeared(path: String, hash: String, size: Long = 4L) =
        AppearedFile(path, hash, size)

    @Test
    fun matcherChangedFileNeedsStrongAnchor() {
        // One exact + one changed: only the exact file maps.
        val weak = detectDirectoryRenames(
            disappeared = listOf(gone("dir/a.txt", "h1"), gone("dir/b.txt", "h2")),
            appeared = listOf(appeared("new/a.txt", "h1"), appeared("new/b.txt", "hX"))
        )
        assertEquals(listOf("dir/a.txt"), weak.map { it.oldPath })

        // Two exact + one changed: the changed file maps too.
        val strong = detectDirectoryRenames(
            disappeared = listOf(
                gone("dir/a.txt", "h1"), gone("dir/b.txt", "h2"), gone("dir/c.txt", "h3")
            ),
            appeared = listOf(
                appeared("new/a.txt", "h1"), appeared("new/b.txt", "h2"),
                appeared("new/c.txt", "hX")
            )
        )
        assertEquals(3, strong.size)
        assertTrue(strong.single { it.oldPath == "dir/c.txt" }.contentChanged)
        assertTrue(strong.filter { it.oldPath != "dir/c.txt" }.none { it.contentChanged })
    }

    @Test
    fun matcherPrefersTopmostPrefixAndIndependentRenames() {
        val pairs = detectDirectoryRenames(
            disappeared = listOf(
                gone("dir/a.txt", "h1"), gone("dir/sub/b.txt", "h2"),
                gone("other/x.txt", "h3")
            ),
            appeared = listOf(
                appeared("renamed/a.txt", "h1"), appeared("renamed/sub/b.txt", "h2"),
                appeared("moved/x.txt", "h3")
            )
        )
        assertEquals(3, pairs.size)
        assertTrue(
            pairs.filter { it.oldPath.startsWith("dir/") }
                .all { it.oldPrefix == "dir" && it.newPrefix == "renamed" },
            "nested file maps via the top directory, not dir/sub: $pairs"
        )
        assertEquals("moved", pairs.single { it.oldPath == "other/x.txt" }.newPrefix)
    }

    @Test
    fun matcherRejectsRootLevelAndUnanchored() {
        // Plain file rename (no directory prefix) is out of scope.
        assertTrue(
            detectDirectoryRenames(
                disappeared = listOf(gone("a.txt", "h1")),
                appeared = listOf(appeared("b.txt", "h1"))
            ).isEmpty()
        )
        // Same relative path but different content, no anchor.
        assertTrue(
            detectDirectoryRenames(
                disappeared = listOf(gone("dir/a.txt", "h1")),
                appeared = listOf(appeared("new/a.txt", "hX"))
            ).isEmpty()
        )
        // Copy (old still tracked/present) never reaches the matcher:
        // with nothing disappeared there is nothing to map.
        assertTrue(
            detectDirectoryRenames(
                disappeared = emptyList(),
                appeared = listOf(appeared("new/a.txt", "h1"))
            ).isEmpty()
        )
    }
}
