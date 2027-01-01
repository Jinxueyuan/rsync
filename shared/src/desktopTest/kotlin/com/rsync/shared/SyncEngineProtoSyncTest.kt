package com.rsync.shared

import com.rsync.shared.crypto.Digest
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.EncryptedMetaPlain
import com.rsync.shared.db.ChunkRef
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.VaultCursor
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
import com.rsync.shared.sync.chunkCountForSize
import com.rsync.shared.sync.encryptedMetaChars
import com.rsync.shared.sync.exceedsEncryptedMetaLimit
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Protocol-alignment (sync engine) regression tests: cursor_expired /
 * cursor-ahead full resync, purged-snapshot changes, remote case-variant
 * preservation, and the encrypted_meta size cap precheck. WS reauth
 * scheduling is covered in SyncEngineP1Test.wsReauthDelayFollowsServerExpiry.
 */
class SyncEngineProtoSyncTest {

    private val vaultId = "vlt_test"
    private val deviceId = "dev_test"

    private inner class FakeServer {
        val changes = Collections.synchronizedList(mutableListOf<ChangeItem>())
        val blobs = ConcurrentHashMap<String, ByteArray>()
        val commitBodies = Collections.synchronizedList(mutableListOf<String>())
        val changesRequests = Collections.synchronizedList(mutableListOf<Long>())

        /** after_cursor values at/above this (and > 0) get 410 cursor_expired. */
        @Volatile var expireAfterCursorAtLeast: Long? = null

        /** When set, latest_cursor is reported as this regardless of rows. */
        @Volatile var forcedLatestCursor: Long? = null
        @Volatile var commitCursor: Long = 100L

        fun httpClient(): HttpClient {
            @OptIn(io.ktor.utils.io.InternalAPI::class)
            val engine = object : HttpClientEngineBase("fake") {
                override val config: HttpClientEngineConfig = HttpClientEngineConfig()
                override suspend fun execute(data: HttpRequestData): HttpResponseData =
                    handle(data)
            }
            return HttpClient(engine) {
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
                        changesRequests.add(after)
                        val expireAt = expireAfterCursorAtLeast
                        if (expireAt != null && after >= expireAt) {
                            respondJson(
                                data, HttpStatusCode.Gone,
                                """{"error":{"code":"cursor_expired","message":"expired"}}"""
                            )
                        } else {
                            val visible = synchronized(changes) {
                                changes.filter { it.cursor > after }.sortedBy { it.cursor }
                            }
                            val latest = forcedLatestCursor ?: synchronized(changes) {
                                changes.maxOfOrNull { it.cursor } ?: after
                            }
                            respondJson(
                                data, HttpStatusCode.OK,
                                apiJson.encodeToString(
                                    ChangesResponse(
                                        latestCursor = latest,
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
                        val baseRevision =
                            mutation["base_revision"]!!.jsonPrimitive.content.toLong()
                        respondJson(
                            data, HttpStatusCode.OK,
                            apiJson.encodeToString(
                                CommitResponse(
                                    cursor = commitCursor,
                                    results = listOf(
                                        CommitResultItem(
                                            fileId, "ver_commit", baseRevision + 1, "committed"
                                        )
                                    )
                                )
                            )
                        )
                    }
                    path.endsWith("/sync-token") -> respondJson(
                        data, HttpStatusCode.OK,
                        apiJson.encodeToString(
                            SyncTokenResponse(vaultId, "tok", 120, 900, "ws://127.0.0.1:18080/ws")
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
        val tmp: File = Files.createTempDirectory("rsync-proto-sync-").toFile()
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

        fun encryptedMeta(fileId: String, plainSize: Long, plainHashes: List<String>): String =
            E2eeEngine.encryptMeta(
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
            revision: Long = 1L
        ): ChangeItem {
            val encrypted = if (content.isEmpty()) {
                emptyList()
            } else {
                listOf(
                    E2eeEngine.encryptChunk(subkeys.contentKey, vaultId, fileId, 0, content)
                )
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
                    fileId, content.size.toLong(), encrypted.map { it.plainSha256 }
                ),
                ciphertextBytes = content.size.toLong() + 41L * encrypted.size,
                chunks = encrypted.map { it.ciphertextSha256 },
                deletedAt = null,
                updatedAt = 2_000L
            )
        }

        /** Changelog row whose snapshot was purged server-side (all nulls). */
        fun purgedChange(
            cursor: Long,
            fileId: String,
            op: String,
            revision: Long
        ): ChangeItem = ChangeItem(
            cursor = cursor,
            op = op,
            fileId = fileId,
            versionId = "ver_remote_$cursor",
            revision = revision,
            encryptedPath = null,
            pathHash = null,
            encryptedMeta = null,
            ciphertextBytes = null,
            chunks = null,
            deletedAt = if (op == "delete") 3_000L else null,
            updatedAt = 3_000L
        )

        suspend fun seedState(
            fileId: String,
            path: String,
            synced: ByteArray,
            disk: ByteArray? = synced,
            revision: Long = 1L,
            versionId: String = "ver_1",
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
                    versionId = versionId,
                    encryptedPath = E2eeEngine.encryptPath(
                        subkeys.pathKey, vaultId, fileId, path
                    ),
                    encryptedMeta = encryptedMeta(
                        fileId, synced.size.toLong(), listOf(chunk.plainSha256)
                    ),
                    ciphertextBytes = synced.size.toLong() + 41L,
                    localMtimeMs = if (file.exists()) file.lastModified() else 0L,
                    localSizeBytes = synced.size.toLong(),
                    wholePlainSha256 = Digest.sha256Hex(synced),
                    chunksJson = encodeChunks(
                        listOf(ChunkRef(chunk.ciphertextSha256, chunk.plainSha256))
                    ),
                    isDeleted = isDeleted,
                    updatedAt = 1L
                )
            )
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

    // --- 1. cursor_expired / cursor-ahead full resync -------------------------

    @Test
    fun cursorExpiredTriggersFullResyncAndPreservesDirtyLocal() = runFixture {
        // Local: a.txt synced at rev1 then edited offline (dirty);
        // gone.txt tracked but absent from the remote replay (kept).
        seedState("fil_a", "a.txt", "old\n".encodeToByteArray())
        File(root, "a.txt").writeBytes("local edit\n".encodeToByteArray())
        File(root, "a.txt").setLastModified(System.currentTimeMillis() + 60_000)
        seedState("fil_gone", "gone.txt", "kept\n".encodeToByteArray())
        db.syncDao().upsertCursor(VaultCursor(vaultId, 50L, 1L))
        // Stored cursor 50 is expired; replay from 0 has a newer a.txt
        // (rev2) plus a brand-new b.txt.
        server.expireAfterCursorAtLeast = 50L
        server.changes.add(
            remoteUpsert(60L, "fil_a", "a.txt", "remote new\n".encodeToByteArray(), revision = 2L)
        )
        server.changes.add(
            remoteUpsert(61L, "fil_b", "b.txt", "bee\n".encodeToByteArray())
        )
        engine.start()
        val events = eventSnapshot()
        assertTrue(
            events.any { it.startsWith("full_resync_started:cursor_expired") },
            "resync started: $events"
        )
        assertTrue(
            events.any { it.startsWith("full_resync_completed") },
            "resync completed: $events"
        )
        assertEquals(
            "remote new\n", File(root, "a.txt").readText(),
            "remote latest applied; events=$events"
        )
        assertEquals("bee\n", File(root, "b.txt").readText(), "new remote file applied")
        assertEquals(
            "kept\n", File(root, "gone.txt").readText(),
            "absent-from-replay tracked file kept, not deleted"
        )
        // Dirty local edit preserved as a conflict copy (and uploaded).
        val conflictCopies = root.listFiles().orEmpty()
            .filter { it.name.contains(".conflict-") }
        assertTrue(
            conflictCopies.any { it.readText() == "local edit\n" },
            "dirty local preserved: ${root.listFiles()?.map { it.name }} events=$events"
        )
        assertEquals(
            61L, db.syncDao().cursorFor(vaultId)?.lastCursor,
            "cursor reset and advanced to latest"
        )
        assertTrue(
            synchronized(server.changesRequests) { server.changesRequests.contains(0L) },
            "replay pulled from cursor 0: ${server.changesRequests}"
        )
    }

    @Test
    fun cursorAheadTriggersFullResync() = runFixture {
        seedState("fil_a", "a.txt", "old\n".encodeToByteArray())
        db.syncDao().upsertCursor(VaultCursor(vaultId, 999L, 1L))
        server.forcedLatestCursor = 5L
        server.changes.add(
            remoteUpsert(5L, "fil_a", "a.txt", "rebuilt\n".encodeToByteArray(), revision = 2L)
        )
        engine.start()
        val events = eventSnapshot()
        assertTrue(
            events.any { it.startsWith("full_resync_started:cursor_ahead") },
            "resync started: $events"
        )
        assertEquals("rebuilt\n", File(root, "a.txt").readText(), "events=$events")
        assertEquals(5L, db.syncDao().cursorFor(vaultId)?.lastCursor)
    }

    @Test
    fun purgedSnapshotDeleteAppliesByFileIdAndPurgedUpsertIsNotPoison() = runFixture {
        seedState("fil_a", "a.txt", "old\n".encodeToByteArray())
        seedState("fil_b", "b.txt", "bee\n".encodeToByteArray())
        // Purged upsert for fil_b (superseded), then purged delete for
        // fil_a, then a normal change: none may wedge the cursor.
        server.changes.add(purgedChange(1L, "fil_b", "upsert", revision = 2L))
        server.changes.add(purgedChange(2L, "fil_a", "delete", revision = 2L))
        server.changes.add(
            remoteUpsert(3L, "fil_c", "c.txt", "see\n".encodeToByteArray())
        )
        engine.start()
        val events = eventSnapshot()
        assertFalse(File(root, "a.txt").exists(), "purged delete applied; events=$events")
        assertTrue(
            db.syncDao().stateFor("fil_a")?.isDeleted == true,
            "tombstone recorded"
        )
        assertEquals("bee\n", File(root, "b.txt").readText(), "purged upsert left file intact")
        assertEquals("see\n", File(root, "c.txt").readText(), "later change applied")
        assertEquals(3L, db.syncDao().cursorFor(vaultId)?.lastCursor, "cursor not wedged")
        assertTrue(
            events.any { it.startsWith("change_snapshot_purged") },
            "purged upsert acknowledged visibly: $events"
        )
        assertFalse(
            events.any { it.startsWith("change_skipped") },
            "purged rows are not poison skips: $events"
        )
    }

    // --- 9. remote case variant preserved -------------------------------------

    @Test
    fun remoteCaseVariantIsPreservedAsConflictCopyNotSkipped() = runFixture {
        seedState("fil_upper", "Foo.txt", "upper\n".encodeToByteArray())
        server.changes.add(
            remoteUpsert(1L, "fil_lower", "foo.txt", "lower\n".encodeToByteArray())
        )
        engine.start()
        val events = eventSnapshot()
        assertEquals("upper\n", File(root, "Foo.txt").readText(), "variant untouched")
        assertFalse(
            events.any { it.startsWith("change_skipped") },
            "remote variant not poison-skipped: $events"
        )
        assertTrue(
            events.any { it.startsWith("path_case_collision_preserved:foo.txt") },
            "preservation visible: $events"
        )
        val state = db.syncDao().stateFor("fil_lower")
        assertNotNull(state, "remote file tracked; events=$events")
        assertTrue(
            state.path.contains(".conflict-"),
            "tracked at conflict path: ${state.path}"
        )
        assertEquals(
            "lower\n", File(root, state.path).readText(),
            "remote content preserved on disk"
        )
        assertEquals(1L, db.syncDao().cursorFor(vaultId)?.lastCursor, "cursor advanced")
        // The rename to the conflict path was committed under fil_lower.
        assertTrue(
            synchronized(server.commitBodies) {
                server.commitBodies.any { it.contains("fil_lower") }
            },
            "rename commit sent: ${server.commitBodies}"
        )
    }

    // --- 11. encrypted_meta cap ------------------------------------------------

    @Test
    fun encryptedMetaCharsFormulaMatchesActualEncoding() = runBlocking {
        E2eeEngine.ensureInitialized()
        val fixture = Fixture()
        try {
            val mtime = 1_798_598_400_000L
            for (chunks in listOf(0, 1, 2, 731, 732)) {
                val size = chunks.toLong() * E2eeEngine.CHUNK_SIZE
                val meta = EncryptedMetaPlain(
                    clientMtimeMs = mtime,
                    plainSizeBytes = size,
                    chunkPlainHashes = List(chunks) { "e".repeat(64) }
                )
                val predicted = encryptedMetaChars(chunks.toLong(), mtime, size)
                if (chunks <= 731) {
                    val encoded = E2eeEngine.encryptMeta(
                        fixture.subkeys.pathKey, vaultId, "fil_x", meta
                    )
                    assertEquals(
                        encoded.length.toLong(), predicted,
                        "formula matches wire length for $chunks chunks"
                    )
                    assertTrue(encoded.length <= 65_536, "$chunks chunks within cap")
                } else {
                    assertTrue(predicted > 65_536, "732 chunks over cap: $predicted")
                }
            }
            // Boundary: 731 full chunks fits, one byte more (732nd chunk) not.
            val maxFitting = 731L * E2eeEngine.CHUNK_SIZE
            assertFalse(exceedsEncryptedMetaLimit(maxFitting, mtime))
            assertTrue(exceedsEncryptedMetaLimit(maxFitting + 1, mtime))
            assertEquals(732L, chunkCountForSize(maxFitting + 1))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun oversizedFileIsSkippedBeforeUploadWithClearEvent() = runFixture {
        // Sparse file just over the cap: no hashing/upload/commit may
        // be attempted for it, and the skip must be explicit.
        val big = File(root, "big.bin")
        java.io.RandomAccessFile(big, "rw").use {
            it.setLength(731L * E2eeEngine.CHUNK_SIZE + 1)
        }
        engine.start()
        val events = eventSnapshot()
        assertTrue(
            events.any { it.startsWith("file_too_large_for_encrypted_meta:big.bin") },
            "clear oversize event: $events"
        )
        assertTrue(
            synchronized(server.commitBodies) { server.commitBodies.isEmpty() },
            "no doomed commit attempted"
        )
        assertTrue(server.blobs.isEmpty(), "no chunks uploaded")
    }
}
