package com.rsync.shared

import com.rsync.shared.db.openSyncDatabase
import com.rsync.shared.network.ApiClient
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
import kotlin.test.assertTrue

/**
 * Protocol-alignment batch (engine side): commit `missing_blobs`
 * repairs only the hashes named in details.missing and retries, and
 * `410 vault_deleted` stops the engine terminally instead of
 * retrying forever. Fake REST server like SyncEngineP0Test.
 */
class SyncEngineProtoTest {

    private val vaultId = "vlt_test"
    private val deviceId = "dev_test"

    private inner class FakeServer {
        val blobs = ConcurrentHashMap<String, ByteArray>()
        val commitChunkLists = Collections.synchronizedList(mutableListOf<List<String>>())
        val uploadedHashes = Collections.synchronizedList(mutableListOf<String>())

        /** First commit answers missing_blobs naming its first chunk. */
        @Volatile var failFirstCommitMissing = false
        @Volatile var vaultDeleted = false
        @Volatile var changesCalls = 0

        private val http: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl: String get() = "http://127.0.0.1:${http.address.port}"

        init {
            http.createContext("/api/v1/") { exchange -> handle(exchange) }
            http.executor = Executors.newCachedThreadPool()
            http.start()
        }

        fun stop() = http.stop(0)

        private fun respondJson(exchange: HttpExchange, status: Int, json: String) {
            val body = json.encodeToByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        private fun handle(exchange: HttpExchange) {
            val path = exchange.requestURI.path
            val method = exchange.requestMethod
            val body = exchange.requestBody.readBytes()
            try {
                if (vaultDeleted && !path.endsWith("/sync-token")) {
                    respondJson(
                        exchange, 410,
                        """{"error":{"code":"vault_deleted","message":"gone"}}"""
                    )
                    return
                }
                when {
                    path.endsWith("/changes") -> {
                        changesCalls++
                        respondJson(
                            exchange, 200,
                            apiJson.encodeToString(
                                ChangesResponse(latestCursor = 0, hasMore = false, changes = emptyList())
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
                        val hash = path.substringAfterLast('/')
                        blobs[hash] = body
                        uploadedHashes.add(hash)
                        respondJson(exchange, 200, "{}")
                    }
                    path.endsWith("/commits") -> {
                        val text = body.decodeToString()
                        val mutation = Json.parseToJsonElement(text).jsonObject["mutations"]!!
                            .jsonArray[0].jsonObject
                        val fileId = mutation["file_id"]!!.jsonPrimitive.content
                        val chunks = mutation["chunks"]?.jsonArray
                            ?.map { it.jsonPrimitive.content } ?: emptyList()
                        commitChunkLists.add(chunks)
                        if (failFirstCommitMissing && commitChunkLists.size == 1) {
                            // Simulate GC grace expiry of the first chunk.
                            blobs.remove(chunks.first())
                            respondJson(
                                exchange, 409,
                                """{"error":{"code":"missing_blobs","message":"missing",""" +
                                    """"details":{"missing":["${chunks.first()}"]}}}"""
                            )
                            return
                        }
                        respondJson(
                            exchange, 200,
                            apiJson.encodeToString(
                                CommitResponse(
                                    cursor = 1,
                                    results = listOf(
                                        CommitResultItem(fileId, "ver_1", 1, "committed")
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

    private inner class Fixture {
        val tmp: File = Files.createTempDirectory("rsync-proto-").toFile()
        val root: File = File(tmp, "root").apply { mkdirs() }
        val vaultKey: ByteArray = ByteArray(32) { it.toByte() }
        val server = FakeServer()
        val db = openSyncDatabase(File(tmp, "db.sqlite").absolutePath)
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val api = ApiClient(server.baseUrl)
        @Volatile var vaultDeletedNotified = false
        val engine = SyncEngine(
            vaultId, "Test Vault", root, deviceId, api, db, vaultKey,
            onEvent = { events.add(it) },
            onVaultDeleted = { vaultDeletedNotified = true }
        )

        fun eventSnapshot(): List<String> = synchronized(events) { events.toList() }

        fun close() {
            runCatching { engine.stop() }
            runCatching { api.close() }
            runCatching { db.close() }
            server.stop()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun missingBlobsRepairsOnlyNamedChunksAndRetriesCommit() = runBlocking<Unit> {
        val fixture = Fixture()
        try {
            fixture.server.failFirstCommitMissing = true
            // > 2 MiB so the file has at least two chunks.
            val content = ByteArray(2 * 1024 * 1024 + 12345) { (it % 251).toByte() }
            File(fixture.root, "big.bin").writeBytes(content)
            fixture.engine.start()
            val commits = synchronized(fixture.server.commitChunkLists) {
                fixture.server.commitChunkLists.toList()
            }
            assertEquals(2, commits.size, "expected failed commit + repaired retry: $commits")
            assertEquals(2, commits[0].size)
            // Only the named (first) chunk was re-encrypted/re-uploaded:
            // its hash changed, the second chunk is untouched.
            assertTrue(commits[1][0] != commits[0][0], "repaired chunk must have a fresh hash")
            assertEquals(commits[0][1], commits[1][1])
            assertTrue(
                fixture.eventSnapshot().any { it.startsWith("missing_blobs_repair:") },
                fixture.eventSnapshot().toString()
            )
            assertTrue(
                fixture.eventSnapshot().any { it == "uploaded:big.bin" },
                fixture.eventSnapshot().toString()
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun vaultDeletedStopsEngineTerminally() = runBlocking<Unit> {
        val fixture = Fixture()
        try {
            fixture.server.vaultDeleted = true
            File(fixture.root, "a.txt").writeText("hello")
            fixture.engine.start()
            assertTrue(fixture.vaultDeletedNotified, fixture.eventSnapshot().toString())
            assertTrue(
                fixture.eventSnapshot().any { it.startsWith("vault_deleted:") },
                fixture.eventSnapshot().toString()
            )
            // No commit was attempted after the terminal pull failure,
            // and the engine did not report a successful start.
            assertEquals(0, fixture.server.commitChunkLists.size)
            assertTrue(
                fixture.eventSnapshot().none { it.startsWith("started:") },
                fixture.eventSnapshot().toString()
            )
        } finally {
            fixture.close()
        }
    }
}
