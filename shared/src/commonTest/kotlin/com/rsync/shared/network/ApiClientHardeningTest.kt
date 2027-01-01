package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.protocol.CommitMutation
import com.rsync.shared.protocol.CommitRequest
import com.rsync.shared.protocol.SnapshotResponse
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
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.io.IOException
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Server-hardening adaptation (API layer): snapshot paging, legacy
 * erased-snapshot normalization in /changes, commit idempotency keys
 * with bounded weak-network retries, and step-up pre-refresh for
 * vault deletion.
 */
class ApiClientHardeningTest {

    private data class Recorded(
        val method: HttpMethod,
        val path: String,
        val query: String,
        val auth: String?,
        val body: String
    )

    private data class Reply(
        val status: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap()
    )

    private class FakeApi(var handler: (Recorded) -> Reply) {
        val requests = mutableListOf<Recorded>()

        @OptIn(io.ktor.utils.io.InternalAPI::class)
        fun httpClient(): HttpClient {
            val engine = object : HttpClientEngineBase("fake") {
                override val config: HttpClientEngineConfig = HttpClientEngineConfig()
                override val supportedCapabilities: Set<HttpClientEngineCapability<*>> =
                    setOf(HttpTimeoutCapability)
                override suspend fun execute(data: HttpRequestData): HttpResponseData {
                    val recorded = Recorded(
                        data.method,
                        data.url.encodedPath,
                        data.url.encodedQuery,
                        data.headers[HttpHeaders.Authorization],
                        (data.body as? TextContent)?.text ?: ""
                    )
                    requests += recorded
                    val reply = handler(recorded)
                    return HttpResponseData(
                        statusCode = HttpStatusCode.fromValue(reply.status),
                        requestTime = GMTDate(),
                        headers = headersOf(
                            *buildMap {
                                put(HttpHeaders.ContentType, listOf("application/json"))
                                reply.headers.forEach { (k, v) -> put(k, listOf(v)) }
                            }.entries.map { it.key to it.value }.toTypedArray()
                        ),
                        version = HttpProtocolVersion.HTTP_1_1,
                        body = ByteReadChannel(reply.body.encodeToByteArray()),
                        callContext = kotlinx.coroutines.Job(data.executionContext)
                    )
                }
            }
            return HttpClient(engine) {
                install(HttpTimeout)
                install(ContentNegotiation) { json(apiJson) }
                install(WebSockets)
            }
        }

        fun count(pathSuffix: String): Int = requests.count { it.path.endsWith(pathSuffix) }
        fun bodies(pathSuffix: String): List<String> =
            requests.filter { it.path.endsWith(pathSuffix) }.map { it.body }
    }

    private fun loginBody(): String =
        """{"user":{"id":"usr_1","email":"a@example.com","quota_bytes":100},""" +
            """"session_id":"ses_1","access_token":"access1",""" +
            """"access_expires_in":900,"refresh_token":"refresh1"}"""

    private fun refreshBody(): String =
        """{"session_id":"ses_1","access_token":"access2",""" +
            """"access_expires_in":900,"refresh_token":"refresh2"}"""

    private fun errorBody(code: String, details: String? = null): String =
        if (details == null) {
            """{"error":{"code":"$code","message":"server text"}}"""
        } else {
            """{"error":{"code":"$code","message":"server text","details":$details}}"""
        }

    private fun commitRequest(idempotencyKey: String? = null): CommitRequest = CommitRequest(
        deviceId = "dev_1",
        mutations = listOf(
            CommitMutation(op = "delete", fileId = "fil_1", baseRevision = 1)
        ),
        idempotencyKey = idempotencyKey
    )

    private fun idempotencyKeyOf(body: String): String =
        Regex(""""idempotency_key":"([^"]*)"""").find(body)?.groupValues?.get(1)
            ?: error("no idempotency_key in body: $body")

    private val commitOk = """{"cursor":7,"results":[]}"""
    private val hashA = "a".repeat(64)

    // -------------------------------------------------------------------
    // /changes snapshot shapes
    // -------------------------------------------------------------------

    @Test
    fun changesNullSnapshotFieldsParse() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/changes") -> Reply(
                    200,
                    """{"latest_cursor":9,"has_more":true,"changes":[""" +
                        // Purged version: whole snapshot null (current server).
                        """{"cursor":8,"op":"delete","file_id":"fil_gone","version_id":"ver_8",""" +
                        """"revision":3,"encrypted_path":null,"path_hash":null,""" +
                        """"encrypted_meta":null,"ciphertext_bytes":null,"chunks":null,""" +
                        """"deleted_at":123,"updated_at":124},""" +
                        // Normal upsert row.
                        """{"cursor":9,"op":"upsert","file_id":"fil_ok","version_id":"ver_9",""" +
                        """"revision":1,"encrypted_path":"enc-path","path_hash":"$hashA",""" +
                        """"encrypted_meta":"enc-meta","ciphertext_bytes":42,""" +
                        """"chunks":["$hashA"],"deleted_at":null,"updated_at":125}]}"""
                )
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            val page = client.changes("vlt_1", afterCursor = 0)
            assertEquals(9, page.latestCursor)
            assertTrue(page.hasMore)
            val purged = page.changes[0]
            assertNull(purged.encryptedPath)
            assertNull(purged.pathHash)
            assertNull(purged.encryptedMeta)
            assertNull(purged.ciphertextBytes)
            assertNull(purged.chunks)
            assertEquals(123, purged.deletedAt)
            val normal = page.changes[1]
            assertEquals("enc-path", normal.encryptedPath)
            assertEquals(hashA, normal.pathHash)
            assertEquals("enc-meta", normal.encryptedMeta)
            assertEquals(42, normal.ciphertextBytes)
            assertEquals(listOf(hashA), normal.chunks)
        } finally {
            client.close()
        }
    }

    @Test
    fun changesLegacyErasedSnapshotNormalized() = runBlocking<Unit> {
        fun row(cursor: Long, snapshot: String): String =
            """{"cursor":$cursor,"op":"upsert","file_id":"fil_$cursor",""" +
                """"version_id":"ver_$cursor","revision":2,$snapshot,""" +
                """"deleted_at":null,"updated_at":100}"""
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/changes") -> Reply(
                    200,
                    """{"latest_cursor":4,"has_more":false,"changes":[""" +
                        // Old server erasure: "" strings, [] chunks, stale bytes.
                        row(
                            1,
                            """"encrypted_path":"","path_hash":"","encrypted_meta":"",""" +
                                """"ciphertext_bytes":123,"chunks":[]"""
                        ) + "," +
                        // Erased path+meta but chunk list left behind.
                        row(
                            2,
                            """"encrypted_path":null,"path_hash":"$hashA","encrypted_meta":"",""" +
                                """"ciphertext_bytes":999,"chunks":["$hashA"]"""
                        ) + "," +
                        // Only path erased: meta/bytes/chunks are real, keep them.
                        row(
                            3,
                            """"encrypted_path":"","path_hash":"$hashA","encrypted_meta":"enc-meta",""" +
                                """"ciphertext_bytes":42,"chunks":["$hashA"]"""
                        ) + "," +
                        // Only hash erased: everything else stays.
                        row(
                            4,
                            """"encrypted_path":"enc-path","path_hash":"","encrypted_meta":"enc-meta",""" +
                                """"ciphertext_bytes":42,"chunks":["$hashA"]"""
                        ) +
                        """]}"""
                )
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            val changes = client.changes("vlt_1", afterCursor = 0).changes

            val legacy = changes[0]
            assertNull(legacy.encryptedPath)
            assertNull(legacy.pathHash)
            assertNull(legacy.encryptedMeta)
            assertNull(legacy.ciphertextBytes)
            assertNull(legacy.chunks)

            val erasedWithChunks = changes[1]
            assertNull(erasedWithChunks.encryptedPath)
            assertNull(erasedWithChunks.encryptedMeta)
            assertEquals(hashA, erasedWithChunks.pathHash)
            assertNull(erasedWithChunks.ciphertextBytes)
            assertNull(erasedWithChunks.chunks)

            val pathOnly = changes[2]
            assertNull(pathOnly.encryptedPath)
            assertEquals("enc-meta", pathOnly.encryptedMeta)
            assertEquals(42, pathOnly.ciphertextBytes)
            assertEquals(listOf(hashA), pathOnly.chunks)

            val hashOnly = changes[3]
            assertEquals("enc-path", hashOnly.encryptedPath)
            assertNull(hashOnly.pathHash)
            assertEquals("enc-meta", hashOnly.encryptedMeta)
            assertEquals(listOf(hashA), hashOnly.chunks)
        } finally {
            client.close()
        }
    }

    @Test
    fun changesLegitEmptyFileNotErased() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/changes") -> Reply(
                    200,
                    """{"latest_cursor":1,"has_more":false,"changes":[""" +
                        """{"cursor":1,"op":"upsert","file_id":"fil_empty","version_id":"ver_1",""" +
                        """"revision":1,"encrypted_path":"enc-path","path_hash":"$hashA",""" +
                        """"encrypted_meta":"enc-meta","ciphertext_bytes":0,"chunks":[],""" +
                        """"deleted_at":null,"updated_at":100}]}"""
                )
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            val empty = client.changes("vlt_1", afterCursor = 0).changes.single()
            assertEquals("enc-path", empty.encryptedPath)
            assertEquals(hashA, empty.pathHash)
            assertEquals("enc-meta", empty.encryptedMeta)
            assertEquals(0, empty.ciphertextBytes)
            assertEquals(emptyList(), empty.chunks)
        } finally {
            client.close()
        }
    }

    // -------------------------------------------------------------------
    // Snapshot
    // -------------------------------------------------------------------

    @Test
    fun snapshotRequestPathAndPagination() = runBlocking<Unit> {
        var page = 0
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/snapshot") -> {
                    page++
                    if (page == 1) {
                        Reply(
                            200,
                            """{"snapshot_cursor":483,"has_more":true,""" +
                                """"next_after_file_id":"fil_9","files":[""" +
                                """{"file_id":"fil_9","version_id":"ver_9","revision":5,""" +
                                """"encrypted_path":"enc-path","path_hash":"$hashA",""" +
                                """"encrypted_meta":"enc-meta","ciphertext_bytes":0,""" +
                                """"chunks":[],"updated_at":1000}]}"""
                        )
                    } else {
                        Reply(
                            200,
                            """{"snapshot_cursor":484,"has_more":false,""" +
                                """"next_after_file_id":null,"files":[]}"""
                        )
                    }
                }
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")

            val first = client.snapshot("vlt_1")
            assertEquals(483, first.snapshotCursor)
            assertTrue(first.hasMore)
            assertEquals("fil_9", first.nextAfterFileId)
            val file = first.files.single()
            assertEquals("fil_9", file.fileId)
            assertEquals("ver_9", file.versionId)
            assertEquals(5, file.revision)
            assertEquals("enc-path", file.encryptedPath)
            assertEquals(hashA, file.pathHash)
            assertEquals("enc-meta", file.encryptedMeta)
            assertEquals(0, file.ciphertextBytes)
            assertEquals(emptyList(), file.chunks)
            assertEquals(1000, file.updatedAt)
            val firstReq = fake.requests.last { it.path.endsWith("/snapshot") }
            assertEquals(HttpMethod.Get, firstReq.method)
            assertTrue(firstReq.path.endsWith("/vaults/vlt_1/snapshot"), firstReq.path)
            assertEquals("limit=100", firstReq.query)

            val second = client.snapshot("vlt_1", afterFileId = first.nextAfterFileId, limit = 200)
            assertEquals(484, second.snapshotCursor)
            assertEquals(false, second.hasMore)
            assertNull(second.nextAfterFileId)
            assertEquals(emptyList(), second.files)
            val secondReq = fake.requests.last { it.path.endsWith("/snapshot") }
            assertEquals("limit=200&after_file_id=fil_9", secondReq.query)

            // Limit range and cursor id are validated locally.
            val before = fake.count("/snapshot")
            assertFailsWith<IllegalArgumentException> { client.snapshot("vlt_1", limit = 0) }
            assertFailsWith<IllegalArgumentException> { client.snapshot("vlt_1", limit = 201) }
            assertFailsWith<IllegalArgumentException> {
                client.snapshot("vlt_1", afterFileId = "fil/evil")
            }
            assertEquals(before, fake.count("/snapshot"))

            // Response defaults: an empty object decodes to an empty page.
            val emptyPage = apiJson.decodeFromString<SnapshotResponse>("{}")
            assertEquals(0, emptyPage.snapshotCursor)
            assertEquals(false, emptyPage.hasMore)
            assertNull(emptyPage.nextAfterFileId)
            assertEquals(emptyList(), emptyPage.files)
        } finally {
            client.close()
        }
    }

    // -------------------------------------------------------------------
    // Commit idempotency + retries
    // -------------------------------------------------------------------

    @Test
    fun commitGeneratesKeyAndRetriesSameBodyOn5xx() = runBlocking<Unit> {
        var commitAttempts = 0
        var failFirstTwo = true
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/commits") -> {
                    commitAttempts++
                    if (failFirstTwo && commitAttempts <= 2) {
                        Reply(500, errorBody("internal_error"))
                    } else {
                        Reply(200, commitOk)
                    }
                }
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val delays = mutableListOf<Long>()
        val client = ApiClient(
            "https://example.com", fake.httpClient(),
            commitRetrySleeper = { delays += it }
        )
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            val resp = client.commit("vlt_1", commitRequest())
            assertEquals(7, resp.cursor)
            assertEquals(3, commitAttempts)
            assertEquals(listOf(250L, 500L), delays)

            val bodies = fake.bodies("/commits")
            assertEquals(3, bodies.size)
            // Identical serialized body (hence identical key) per retry.
            assertTrue(bodies.all { it == bodies[0] }, bodies.toString())
            val generatedKey = idempotencyKeyOf(bodies[0])
            assertEquals(26, generatedKey.length, generatedKey)

            // A new call generates a new key.
            failFirstTwo = false
            client.commit("vlt_1", commitRequest())
            val secondKey = idempotencyKeyOf(fake.bodies("/commits").last())
            assertNotEquals(generatedKey, secondKey)

            // Empty supplied key also generates; explicit key is kept.
            client.commit("vlt_1", commitRequest(idempotencyKey = ""))
            assertEquals(26, idempotencyKeyOf(fake.bodies("/commits").last()).length)
            client.commit("vlt_1", commitRequest(idempotencyKey = "caller-key-1"))
            assertEquals("caller-key-1", idempotencyKeyOf(fake.bodies("/commits").last()))

            // Wire name is snake_case.
            assertTrue(
                "\"idempotency_key\":\"caller-key-1\"" in
                    apiJson.encodeToString(commitRequest(idempotencyKey = "caller-key-1"))
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun commitRetriesNetwork408And429WithClampedRetryAfter() = runBlocking<Unit> {
        var commitAttempts = 0
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/commits") -> {
                    commitAttempts++
                    when (commitAttempts) {
                        // Transport failure: no definitive answer.
                        1 -> throw IOException("connection reset")
                        // Rate limited with a huge Retry-After: clamped.
                        2 -> Reply(
                            429,
                            errorBody("rate_limited", """{"retry_after":60}"""),
                            headers = mapOf(HttpHeaders.RetryAfter to "60")
                        )
                        else -> Reply(200, commitOk)
                    }
                }
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val delays = mutableListOf<Long>()
        val client = ApiClient(
            "https://example.com", fake.httpClient(),
            commitRetrySleeper = { delays += it }
        )
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            client.commit("vlt_1", commitRequest())
            assertEquals(3, commitAttempts)
            // 250ms network backoff, then Retry-After 60s clamped to 5s.
            assertEquals(listOf(250L, 5_000L), delays)
            val bodies = fake.bodies("/commits")
            assertTrue(bodies.all { it == bodies[0] }, bodies.toString())

            // 408 is retryable too.
            commitAttempts = 0
            delays.clear()
            fake.handler = { req ->
                when {
                    req.path.endsWith("/commits") -> {
                        commitAttempts++
                        if (commitAttempts == 1) {
                            Reply(408, errorBody("request_timeout"))
                        } else {
                            Reply(200, commitOk)
                        }
                    }
                    else -> Reply(404, errorBody("not_found"))
                }
            }
            client.commit("vlt_1", commitRequest())
            assertEquals(2, commitAttempts)
            assertEquals(listOf(250L), delays)
        } finally {
            client.close()
        }
    }

    @Test
    fun commitDoesNotRetry4xxAndExhaustsAfterThreeAttempts() = runBlocking<Unit> {
        var mode = "conflict"
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/commits") -> when (mode) {
                    "conflict" -> Reply(409, errorBody("stale_revision"))
                    else -> Reply(503, errorBody("internal_error"))
                }
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val delays = mutableListOf<Long>()
        val client = ApiClient(
            "https://example.com", fake.httpClient(),
            commitRetrySleeper = { delays += it }
        )
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")

            // 4xx business error: definitive, no retry, no backoff.
            val conflict = assertFailsWith<ApiException> {
                client.commit("vlt_1", commitRequest())
            }
            assertEquals(409, conflict.status)
            assertEquals(1, fake.count("/commits"))
            assertEquals(emptyList(), delays)
            val conflictKey = idempotencyKeyOf(fake.bodies("/commits").single())

            // Persistent 5xx: exactly 3 attempts, then surface.
            mode = "down"
            val down = assertFailsWith<ApiException> {
                client.commit("vlt_1", commitRequest())
            }
            assertEquals(503, down.status)
            assertEquals(1 + 3, fake.count("/commits"))
            assertEquals(listOf(250L, 500L), delays)
            val retryBodies = fake.bodies("/commits").drop(1)
            assertTrue(retryBodies.all { it == retryBodies[0] }, retryBodies.toString())
            // The exhausted call still used its own fresh key.
            assertNotEquals(conflictKey, idempotencyKeyOf(retryBodies[0]))
        } finally {
            client.close()
        }
    }

    @Test
    fun commitIdempotencyKeyLengthValidated() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/commits") -> Reply(200, commitOk)
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            assertFailsWith<IllegalArgumentException> {
                client.commit("vlt_1", commitRequest(idempotencyKey = "k".repeat(129)))
            }
            assertEquals(0, fake.count("/commits"))
            // Boundary: 128 chars is accepted as-is.
            client.commit("vlt_1", commitRequest(idempotencyKey = "k".repeat(128)))
            assertEquals("k".repeat(128), idempotencyKeyOf(fake.bodies("/commits").single()))
        } finally {
            client.close()
        }
    }

    @Test
    fun commit401RefreshReplaysSameBody() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/auth/refresh") -> Reply(200, refreshBody())
                req.path.endsWith("/commits") ->
                    if (req.auth == "Bearer access2") Reply(200, commitOk)
                    else Reply(401, errorBody("unauthorized"))
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            // Idempotency-keyed commit replays after the 401 refresh
            // instead of surfacing the 401 to the caller.
            val resp = client.commit("vlt_1", commitRequest())
            assertEquals(7, resp.cursor)
            assertEquals(1, fake.count("/auth/refresh"))
            assertEquals(2, fake.count("/commits"))
            val bodies = fake.bodies("/commits")
            assertEquals(bodies[0], bodies[1])
        } finally {
            client.close()
        }
    }

    // -------------------------------------------------------------------
    // deleteVault step-up
    // -------------------------------------------------------------------

    @Test
    fun deleteVaultPreRefreshesWhenTokenOld() = runBlocking<Unit> {
        var now = 1_000_000L
        var requireFresh = false
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/auth/refresh") -> Reply(200, refreshBody())
                req.method == HttpMethod.Delete && req.path.endsWith("/vaults/vlt_1") ->
                    if (!requireFresh || req.auth == "Bearer access2") {
                        Reply(202, """{"status":"deleting"}""")
                    } else {
                        Reply(403, errorBody("step_up_required"))
                    }
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient(), clock = { now })
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")

            // Young token: no pre-refresh.
            now += 60_000
            client.deleteVault("vlt_1")
            assertEquals(0, fake.count("/auth/refresh"))
            assertEquals(1, fake.count("/vaults/vlt_1"))

            // Age reaches the 540s pre-refresh threshold: refresh first,
            // then a single DELETE with the fresh token (no 403 eaten).
            requireFresh = true
            now += 480_000 // age 540s, still inside 900s expiry
            client.deleteVault("vlt_1")
            assertEquals(1, fake.count("/auth/refresh"))
            assertEquals(2, fake.count("/vaults/vlt_1"))
            assertEquals(
                "Bearer access2",
                fake.requests.last { it.path.endsWith("/vaults/vlt_1") }.auth
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun deleteVaultStepUp403RefreshesAndRetriesOnceThenSurfaces() = runBlocking<Unit> {
        var alwaysStepUp = false
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/auth/refresh") -> Reply(200, refreshBody())
                req.method == HttpMethod.Delete && req.path.endsWith("/vaults/vlt_1") ->
                    if (!alwaysStepUp && req.auth == "Bearer access2") {
                        Reply(202, """{"status":"deleting"}""")
                    } else {
                        Reply(403, errorBody("step_up_required"))
                    }
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            // Locally young token, server still demands step-up:
            // authorize refreshes and retries exactly once.
            client.deleteVault("vlt_1")
            assertEquals(2, fake.count("/vaults/vlt_1"))
            assertEquals(1, fake.count("/auth/refresh"))

            // Refresh cannot help: step_up_required surfaces as-is for
            // re-login guidance, with exactly one refresh+retry.
            alwaysStepUp = true
            val error = assertFailsWith<ApiException> { client.deleteVault("vlt_1") }
            assertEquals(403, error.status)
            assertEquals("step_up_required", error.code)
            assertEquals(4, fake.count("/vaults/vlt_1"))
            assertEquals(2, fake.count("/auth/refresh"))
        } finally {
            client.close()
        }
    }

    @Test
    fun deleteVaultUnknownAgePreRefreshFailureHandling() = runBlocking<Unit> {
        // Restored session: token age unknown, so deleteVault refreshes
        // first. A transient refresh failure is not terminal — the
        // current token may still be inside the step-up window.
        var refreshStatus = 500
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/refresh") ->
                    if (refreshStatus == 200) Reply(200, refreshBody())
                    else Reply(refreshStatus, errorBody("internal_error"))
                req.method == HttpMethod.Delete && req.path.endsWith("/vaults/vlt_1") ->
                    Reply(202, """{"status":"deleting"}""")
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.loadTokens(
                StoredTokens("access1", "refresh1", "ses_1", origin = "https://example.com")
            )
            client.deleteVault("vlt_1")
            assertEquals(1, fake.count("/auth/refresh"))
            assertEquals(1, fake.count("/vaults/vlt_1"))
        } finally {
            client.close()
        }

        // Terminal refresh failure (session revoked): surface it and do
        // not attempt the DELETE with a dead session.
        val revokedFake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/refresh") ->
                    Reply(401, errorBody("session_revoked"))
                req.method == HttpMethod.Delete ->
                    Reply(202, """{"status":"deleting"}""")
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val revokedClient = ApiClient("https://example.com", revokedFake.httpClient())
        try {
            revokedClient.loadTokens(
                StoredTokens("access1", "refresh1", "ses_1", origin = "https://example.com")
            )
            val error = assertFailsWith<ApiException> { revokedClient.deleteVault("vlt_1") }
            assertEquals("session_revoked", error.code)
            assertEquals(0, revokedFake.count("/vaults/vlt_1"))
        } finally {
            revokedClient.close()
        }
    }

    // -------------------------------------------------------------------
    // Transport failures: wrapping, GET retry, no POST replay
    // -------------------------------------------------------------------

    @Test
    fun getTransportFailureRetriesOnceAndRecovers() = runBlocking<Unit> {
        var configAttempts = 0
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/config") -> {
                    configAttempts++
                    if (configAttempts == 1) {
                        throw IOException("Socket timeout has expired [url=https://example.com]")
                    }
                    Reply(
                        200,
                        """{"turnstile_site_key":null,"email_verification_enabled":false}"""
                    )
                }
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            val config = client.fetchServerConfig()
            assertEquals(2, configAttempts)
            assertNull(config.turnstileSiteKey)
        } finally {
            client.close()
        }
    }

    @Test
    fun getTransportFailureExhaustsWrappedAsNetworkTimeout() = runBlocking<Unit> {
        var configAttempts = 0
        val fake = FakeApi { req ->
            configAttempts++
            throw IOException("Socket timeout has expired [url=https://example.com]")
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            val error = assertFailsWith<ApiException> { client.fetchServerConfig() }
            // Exactly one retry, then a typed/localized error: raw Ktor
            // text (with URL) must not surface as the message.
            assertEquals(2, configAttempts)
            assertEquals(0, error.status)
            assertEquals("network_timeout", error.code)
            assertTrue(error.message.contains("超时"), error.message)
            assertTrue(!error.message.contains("example.com"), error.message)
        } finally {
            client.close()
        }
    }

    @Test
    fun postTransportFailureNotReplayedWrappedAsNetworkError() = runBlocking<Unit> {
        var loginAttempts = 0
        val fake = FakeApi { req ->
            loginAttempts++
            throw IOException("connection reset")
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            val error = assertFailsWith<ApiException> {
                client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            }
            // Turnstile tokens are single-use: never replay the POST.
            assertEquals(1, loginAttempts)
            assertEquals("network_error", error.code)
            assertTrue(!error.message.contains("connection reset"), error.message)
        } finally {
            client.close()
        }
    }
}
