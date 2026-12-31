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
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit-level regression tests for the sync-engine P0 fixes (remote rename,
 * remote delete vs dirty local file, startup-scan mass-delete guard, and
 * commit-cursor handling). Unlike SyncIntegrationTest these need no real
 * server: a JDK HttpServer fakes the REST API while the engine, Room DB and
 * E2EE crypto are the real ones. Each test drives the engine through
 * start() (initial pull + startup scan), which is where all four bugs lived.
 */
class SyncEngineP0Test {

    private val vaultId = "vlt_test"
    private val deviceId = "dev_test"

    /** Minimal fake of the sync REST API with scriptable changelog visibility. */
    private inner class FakeServer {
        val changes = Collections.synchronizedList(mutableListOf<ChangeItem>())
        val blobs = ConcurrentHashMap<String, ByteArray>()
        val commitBodies = Collections.synchronizedList(mutableListOf<String>())

        /** Changes with cursor above this are hidden until a commit reveals them. */
        @Volatile var visibleUpTo: Long = Long.MAX_VALUE
        @Volatile var commitCursor: Long = 100L
        @Volatile var commitVersionId: String = "ver_commit"

        private val http: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl: String get() = "http://127.0.0.1:${http.address.port}"

        init {
            http.createContext("/api/v1/") { exchange -> handle(exchange) }
            http.executor = Executors.newCachedThreadPool()
            http.start()
        }

        fun stop() = http.stop(0)

        private fun respond(exchange: HttpExchange, status: Int, body: ByteArray, contentType: String) {
            exchange.responseHeaders.set("Content-Type", contentType)
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        private fun respondJson(exchange: HttpExchange, status: Int, json: String) =
            respond(exchange, status, json.encodeToByteArray(), "application/json")

        private fun handle(exchange: HttpExchange) {
            val path = exchange.requestURI.path
            val method = exchange.requestMethod
            val body = exchange.requestBody.readBytes()
            try {
                when {
                    path.endsWith("/changes") -> {
                        val after = exchange.requestURI.rawQuery
                            ?.split('&')?.firstOrNull { it.startsWith("after_cursor=") }
                            ?.substringAfter('=')?.toLongOrNull() ?: 0L
                        val visible = synchronized(changes) {
                            changes.filter { it.cursor > after && it.cursor <= visibleUpTo }
                                .sortedBy { it.cursor }
                        }
                        val latest = synchronized(changes) {
                            changes.filter { it.cursor <= visibleUpTo }.maxOfOrNull { it.cursor } ?: after
                        }
                        respondJson(
                            exchange, 200,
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
                            exchange, 200,
                            apiJson.encodeToString(
                                MissingBlobsResponse(hashes.filter { !blobs.containsKey(it) })
                            )
                        )
                    }
                    path.contains("/blobs/") && method == "PUT" -> {
                        blobs[path.substringAfterLast('/')] = body
                        respondJson(exchange, 200, "{}")
                    }
                    path.contains("/blobs/") && method == "GET" -> {
                        val bytes = blobs[path.substringAfterLast('/')]
                        if (bytes == null) {
                            respondJson(exchange, 404, """{"error":{"code":"not_found","message":"no blob"}}""")
                        } else {
                            respond(exchange, 200, bytes, "application/octet-stream")
                        }
                    }
                    path.endsWith("/commits") -> {
                        val text = body.decodeToString()
                        commitBodies.add(text)
                        val mutation = Json.parseToJsonElement(text).jsonObject["mutations"]!!
                            .jsonArray[0].jsonObject
                        val fileId = mutation["file_id"]!!.jsonPrimitive.content
                        val baseRevision = mutation["base_revision"]!!.jsonPrimitive.content.toLong()
                        // Reveal scripted intervening changes + our echo, as the
                        // real server would once our commit lands after them.
                        visibleUpTo = maxOf(visibleUpTo, commitCursor)
                        respondJson(
                            exchange, 200,
                            apiJson.encodeToString(
                                CommitResponse(
                                    cursor = commitCursor,
                                    results = listOf(
                                        CommitResultItem(fileId, commitVersionId, baseRevision + 1, "committed")
                                    )
                                )
                            )
                        )
                    }
                    path.endsWith("/sync-token") -> respondJson(
                        exchange, 200,
                        apiJson.encodeToString(
                            SyncTokenResponse(vaultId, "tok", 60, 60, "ws://127.0.0.1:1/ws")
                        )
                    )
                    else -> respondJson(
                        exchange, 404,
                        """{"error":{"code":"not_found","message":"unknown route"}}"""
                    )
                }
            } catch (e: Exception) {
                respondJson(
                    exchange, 500,
                    """{"error":{"code":"internal","message":"${e.message}"}}"""
                )
            }
        }
    }

    private inner class Fixture(rootExists: Boolean = true) {
        val tmp: File = Files.createTempDirectory("rsync-p0-").toFile()
        val root: File = File(tmp, "root").apply { if (rootExists) mkdirs() }
        val vaultKey: ByteArray = ByteArray(32) { it.toByte() }
        val subkeys = E2eeEngine.deriveSubkeys(vaultKey)
        val server = FakeServer()
        val db = openSyncDatabase(File(tmp, "db.sqlite").absolutePath)
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val api = ApiClient(server.baseUrl)
        val engine = SyncEngine(
            vaultId, "Test Vault", root, deviceId, api, db, vaultKey,
            onEvent = { events.add(it) }
        )

        fun eventSnapshot(): List<String> = synchronized(events) { events.toList() }

        fun sentinelFile(): File = File(root, ".rsync-state/vault-$vaultId.sentinel")

        fun writeSentinel() {
            sentinelFile().parentFile?.mkdirs()
            sentinelFile().writeText(vaultId + "\n")
        }

        fun conflictFiles(): List<File> =
            if (!root.exists()) emptyList()
            else root.walkTopDown().filter { it.isFile && it.name.contains(".conflict-") }.toList()

        private fun encryptedMeta(fileId: String, content: ByteArray, plainHashes: List<String>): String =
            E2eeEngine.encryptMeta(
                subkeys.pathKey, vaultId, fileId,
                EncryptedMetaPlain(
                    clientMtimeMs = 1_000L,
                    plainSizeBytes = content.size.toLong(),
                    chunkPlainHashes = plainHashes
                )
            )

        /**
         * Seeds a tracked file whose synced content is [synced]; the bytes on
         * disk are [disk] (null = absent, different from [synced] = dirty).
         */
        suspend fun seedState(
            fileId: String,
            path: String,
            synced: ByteArray,
            disk: ByteArray? = synced,
            revision: Long = 1L,
            versionId: String = "ver_1"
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
                    encryptedPath = E2eeEngine.encryptPath(subkeys.pathKey, vaultId, fileId, path),
                    encryptedMeta = encryptedMeta(fileId, synced, listOf(chunk.plainSha256)),
                    ciphertextBytes = synced.size.toLong() + 41L,
                    localMtimeMs = if (file.exists()) file.lastModified() else 0L,
                    localSizeBytes = synced.size.toLong(),
                    wholePlainSha256 = Digest.sha256Hex(synced),
                    chunksJson = encodeChunks(listOf(ChunkRef(chunk.ciphertextSha256, chunk.plainSha256))),
                    isDeleted = false,
                    updatedAt = 1L
                )
            )
        }

        fun remoteUpsert(
            cursor: Long,
            fileId: String,
            path: String,
            content: ByteArray,
            revision: Long = 2L,
            versionId: String = "ver_remote_$cursor"
        ): ChangeItem {
            val chunk = E2eeEngine.encryptChunk(subkeys.contentKey, vaultId, fileId, 0, content)
            server.blobs[chunk.ciphertextSha256] = chunk.wire
            return ChangeItem(
                cursor = cursor,
                op = "upsert",
                fileId = fileId,
                versionId = versionId,
                revision = revision,
                encryptedPath = E2eeEngine.encryptPath(subkeys.pathKey, vaultId, fileId, path),
                pathHash = E2eeEngine.pathHash(subkeys.pathMacKey, path),
                encryptedMeta = encryptedMeta(fileId, content, listOf(chunk.plainSha256)),
                ciphertextBytes = content.size.toLong() + 41L,
                chunks = listOf(chunk.ciphertextSha256),
                deletedAt = null,
                updatedAt = 2_000L
            )
        }

        fun remoteDelete(
            cursor: Long,
            fileId: String,
            path: String,
            revision: Long = 2L,
            versionId: String = "ver_remote_$cursor"
        ): ChangeItem = ChangeItem(
            cursor = cursor,
            op = "delete",
            fileId = fileId,
            versionId = versionId,
            revision = revision,
            encryptedPath = E2eeEngine.encryptPath(subkeys.pathKey, vaultId, fileId, path),
            pathHash = E2eeEngine.pathHash(subkeys.pathMacKey, path),
            encryptedMeta = encryptedMeta(fileId, ByteArray(0), emptyList()),
            ciphertextBytes = 0L,
            chunks = emptyList(),
            deletedAt = 3_000L,
            updatedAt = 3_000L
        )

        fun close() {
            engine.stop()
            api.close()
            server.stop()
        }
    }

    private fun runFixture(rootExists: Boolean = true, block: suspend Fixture.() -> Unit) = runBlocking {
        E2eeEngine.ensureInitialized()
        val fixture = Fixture(rootExists)
        try {
            fixture.block()
        } finally {
            fixture.close()
        }
    }

    // --- Item 4: remote rename ------------------------------------------------

    @Test
    fun remoteRenameCleanLocalFileMovesInsteadOfCopying() = runFixture {
        seedState("fil_a", "old.txt", "original\n".encodeToByteArray())
        server.changes.add(
            remoteUpsert(1L, "fil_a", "new.txt", "remote content\n".encodeToByteArray())
        )
        engine.start()
        assertFalse(File(root, "old.txt").exists(), "old path removed after rename; events=${eventSnapshot()}")
        assertEquals("remote content\n", File(root, "new.txt").readText())
        assertTrue(conflictFiles().isEmpty(), "clean rename creates no conflict copy: ${conflictFiles()}")
        assertTrue(server.commitBodies.isEmpty(), "clean rename uploads nothing: ${server.commitBodies}")
        assertEquals("new.txt", db.syncDao().stateFor("fil_a")?.path)
    }

    @Test
    fun remoteRenameDirtyLocalFileBecomesConflictCopyFromOldPath() = runFixture {
        seedState(
            "fil_a", "old.txt",
            synced = "original\n".encodeToByteArray(),
            disk = "local dirty edit\n".encodeToByteArray()
        )
        server.changes.add(
            remoteUpsert(1L, "fil_a", "new.txt", "remote content\n".encodeToByteArray())
        )
        engine.start()
        assertFalse(File(root, "old.txt").exists(), "old path removed after rename; events=${eventSnapshot()}")
        assertEquals("remote content\n", File(root, "new.txt").readText())
        val conflicts = conflictFiles()
        assertEquals(1, conflicts.size, "exactly one conflict copy: $conflicts")
        assertEquals("local dirty edit\n", conflicts[0].readText(), "conflict content read from old path")
        assertEquals(1, server.commitBodies.size, "conflict copy uploaded")
    }

    // --- Item 5: remote delete vs dirty local file ----------------------------

    @Test
    fun remoteDeletePreservesDirtyLocalFileAsConflictCopy() = runFixture {
        seedState(
            "fil_a", "a.txt",
            synced = "original\n".encodeToByteArray(),
            disk = "unsynced local edit\n".encodeToByteArray()
        )
        server.changes.add(remoteDelete(1L, "fil_a", "a.txt"))
        engine.start()
        assertFalse(File(root, "a.txt").exists(), "original removed by remote delete; events=${eventSnapshot()}")
        val conflicts = conflictFiles()
        assertEquals(1, conflicts.size, "exactly one conflict copy: $conflicts")
        assertEquals("unsynced local edit\n", conflicts[0].readText())
        assertEquals(1, server.commitBodies.size, "conflict copy uploaded")
        assertTrue(db.syncDao().stateFor("fil_a")?.isDeleted == true, "tombstone recorded")
    }

    @Test
    fun remoteDeleteCleanLocalFileDeletesWithoutConflict() = runFixture {
        seedState("fil_a", "a.txt", "original\n".encodeToByteArray())
        server.changes.add(remoteDelete(1L, "fil_a", "a.txt"))
        engine.start()
        assertFalse(File(root, "a.txt").exists())
        assertTrue(conflictFiles().isEmpty(), "clean delete creates no conflict copy")
        assertTrue(server.commitBodies.isEmpty(), "clean delete uploads nothing")
        assertTrue(db.syncDao().stateFor("fil_a")?.isDeleted == true)
    }

    // --- Item 6: startup-scan mass-delete guard --------------------------------

    @Test
    fun emptyRootWithoutSentinelAbortsMassDelete() = runFixture {
        for (i in 0 until 30) {
            seedState("fil_$i", "f$i.txt", "content $i\n".encodeToByteArray(), disk = null)
        }
        engine.start()
        assertTrue(server.commitBodies.isEmpty(), "no deletes committed: ${server.commitBodies}")
        assertTrue(
            eventSnapshot().any { it.startsWith("scan_delete_aborted:empty_root_without_sentinel") },
            "abort event emitted: ${eventSnapshot()}"
        )
        assertTrue(
            db.syncDao().statesForVault(vaultId).none { it.isDeleted },
            "tracked states untouched"
        )
        assertFalse(sentinelFile().exists(), "sentinel not written for an implausible scan")
    }

    @Test
    fun bulkDeleteAboveThresholdAbortsEvenWithSentinel() = runFixture {
        writeSentinel()
        seedState("fil_keep", "keep.txt", "keep\n".encodeToByteArray())
        for (i in 0 until 29) {
            seedState("fil_$i", "f$i.txt", "content $i\n".encodeToByteArray(), disk = null)
        }
        engine.start()
        assertTrue(server.commitBodies.isEmpty(), "no deletes committed: ${server.commitBodies}")
        assertTrue(
            eventSnapshot().any { it.startsWith("scan_delete_aborted:bulk_delete") },
            "bulk-delete abort event emitted: ${eventSnapshot()}"
        )
        assertTrue(db.syncDao().statesForVault(vaultId).none { it.isDeleted })
    }

    @Test
    fun smallDeletePropagatesAndWritesSentinelForStockUser() = runFixture {
        // No sentinel (pre-upgrade install), plausible non-empty scan, one
        // genuinely deleted file: sentinel is backfilled and the delete goes out.
        seedState("fil_keep", "keep.txt", "keep\n".encodeToByteArray())
        seedState("fil_gone", "gone.txt", "gone\n".encodeToByteArray(), disk = null)
        engine.start()
        assertEquals(1, server.commitBodies.size, "one delete committed: ${server.commitBodies}")
        assertTrue(server.commitBodies[0].contains("\"op\":\"delete\""), server.commitBodies[0])
        assertTrue(sentinelFile().isFile, "sentinel backfilled")
        assertEquals(vaultId, sentinelFile().readText().trim())
        assertTrue(db.syncDao().stateFor("fil_gone")?.isDeleted == true)
    }

    @Test
    fun missingRootWithTrackedFilesIsNotRecreated() = runFixture(rootExists = false) {
        seedState("fil_a", "a.txt", "original\n".encodeToByteArray(), disk = null)
        engine.start()
        assertFalse(root.exists(), "missing root not recreated as empty directory")
        assertTrue(server.commitBodies.isEmpty(), "no deletes committed")
        assertTrue(
            eventSnapshot().any { it.startsWith("root_missing:") },
            "root_missing event emitted: ${eventSnapshot()}"
        )
        assertTrue(db.syncDao().stateFor("fil_a")?.isDeleted == false)
    }

    @Test
    fun walkErrorAbortsDeletePropagation() = runFixture {
        writeSentinel()
        seedState("fil_keep", "keep.txt", "keep\n".encodeToByteArray())
        seedState("fil_secret", "sub/secret.txt", "secret\n".encodeToByteArray())
        val sub = File(root, "sub")
        sub.setReadable(false, false)
        try {
            if (sub.listFiles() != null) {
                // Running as root / permissions not enforced: cannot simulate.
                return@runFixture
            }
            engine.start()
            assertTrue(server.commitBodies.isEmpty(), "no deletes committed: ${server.commitBodies}")
            assertTrue(
                eventSnapshot().any { it.startsWith("scan_delete_aborted:walk_error") },
                "walk-error abort event emitted: ${eventSnapshot()}"
            )
        } finally {
            sub.setReadable(true, false)
        }
    }

    // --- Item 7: commit cursor must not skip intervening changes ---------------

    @Test
    fun upsertCommitPullsInterveningChangeInsteadOfSkippingIt() = runFixture {
        // Local cursor at 4. Another device committed b.txt at cursor 5; our
        // upload of a.txt then lands at cursor 6. Jumping straight to 6 (the
        // old behaviour) would skip cursor 5 forever.
        db.syncDao().upsertCursor(VaultCursor(vaultId, 4L, 1L))
        seedState(
            "fil_a", "a.txt",
            synced = "old\n".encodeToByteArray(),
            disk = "new local\n".encodeToByteArray()
        )
        server.changes.add(
            remoteUpsert(5L, "fil_b", "b.txt", "from other device\n".encodeToByteArray(),
                revision = 1L, versionId = "ver_other")
        )
        server.changes.add(
            remoteUpsert(6L, "fil_a", "a.txt", "new local\n".encodeToByteArray(),
                revision = 2L, versionId = "ver_echo")
        )
        server.visibleUpTo = 4L
        server.commitCursor = 6L
        server.commitVersionId = "ver_echo"
        engine.start()
        assertEquals(
            "from other device\n", File(root, "b.txt").takeIf { it.exists() }?.readText(),
            "intervening change applied; events=${eventSnapshot()}"
        )
        assertEquals("new local\n", File(root, "a.txt").readText(), "own echo did not clobber local file")
        assertTrue(conflictFiles().isEmpty(), "own echo created no conflict copy")
        assertEquals(6L, db.syncDao().cursorFor(vaultId)?.lastCursor)
        assertEquals(1, server.commitBodies.size, "only the a.txt upload was committed")
    }

    @Test
    fun deleteCommitPullsInterveningChangeInsteadOfSkippingIt() = runFixture {
        writeSentinel()
        db.syncDao().upsertCursor(VaultCursor(vaultId, 4L, 1L))
        seedState("fil_a", "a.txt", "original\n".encodeToByteArray(), disk = null)
        server.changes.add(
            remoteUpsert(5L, "fil_b", "b.txt", "from other device\n".encodeToByteArray(),
                revision = 1L, versionId = "ver_other")
        )
        server.changes.add(
            remoteDelete(6L, "fil_a", "a.txt", revision = 2L, versionId = "ver_echo_del")
        )
        server.visibleUpTo = 4L
        server.commitCursor = 6L
        server.commitVersionId = "ver_echo_del"
        engine.start()
        assertEquals(
            "from other device\n", File(root, "b.txt").takeIf { it.exists() }?.readText(),
            "intervening change applied; events=${eventSnapshot()}"
        )
        assertFalse(File(root, "a.txt").exists())
        assertTrue(db.syncDao().stateFor("fil_a")?.isDeleted == true)
        assertEquals(6L, db.syncDao().cursorFor(vaultId)?.lastCursor)
        assertEquals(1, server.commitBodies.size, "only the a.txt delete was committed")
    }
}
