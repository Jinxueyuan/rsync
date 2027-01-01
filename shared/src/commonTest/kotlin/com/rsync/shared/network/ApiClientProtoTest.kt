package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.app.SERVER_CONFIG_TTL_MILLIS
import com.rsync.shared.app.isServerConfigFresh
import com.rsync.shared.crypto.KeyEnvelopeDto
import com.rsync.shared.crypto.KdfParamsDto
import com.rsync.shared.protocol.CreateVaultRequest
import com.rsync.shared.protocol.PurgeRequest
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Protocol-alignment batch (network/API): step-up refresh for purge,
 * typed error details, session_revoked/vault_deleted terminal
 * handling, retention omission, config TTL, limit alignment and the
 * deleted composite cursor.
 */
class ApiClientProtoTest {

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

    private val purgeOk =
        """{"dry_run":true,"deleted_versions":3,"reclaimable_bytes":42,"status":"ok"}"""

    @Test
    fun purgeWithinStepUpWindowDoesNotRefresh() = runBlocking<Unit> {
        var now = 1_000_000L
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/history/purge") -> Reply(200, purgeOk)
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient(), clock = { now })
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            now += 300_000 // token age 300s < 600s window
            val resp = client.purge("vlt_1", PurgeRequest(mode = "all_history"))
            assertEquals(3, resp.deletedVersions)
            assertEquals(0, fake.count("/auth/refresh"))
        } finally {
            client.close()
        }
    }

    @Test
    fun purgeWithOldTokenRefreshesFirst() = runBlocking<Unit> {
        var now = 1_000_000L
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/auth/refresh") -> Reply(200, refreshBody())
                req.path.endsWith("/history/purge") ->
                    // Only the refreshed token is inside the step-up window.
                    if (req.auth == "Bearer access2") Reply(200, purgeOk)
                    else Reply(403, errorBody("step_up_required"))
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient(), clock = { now })
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            now += 700_000 // age 700s > 600s, still inside 900s expiry
            val resp = client.purge("vlt_1", PurgeRequest(mode = "all_history"))
            assertEquals(3, resp.deletedVersions)
            assertEquals(1, fake.count("/auth/refresh"))
            assertEquals(1, fake.count("/history/purge"))
        } finally {
            client.close()
        }
    }

    @Test
    fun purgeStepUpRequiredRefreshesAndRetriesOnce() = runBlocking<Unit> {
        var now = 1_000_000L
        var purgeAttempts = 0
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/auth/refresh") -> Reply(200, refreshBody())
                req.path.endsWith("/history/purge") -> {
                    purgeAttempts++
                    // Server clock disagrees: first attempt step-up,
                    // retry with the refreshed token succeeds.
                    if (req.auth == "Bearer access2") Reply(200, purgeOk)
                    else Reply(403, errorBody("step_up_required"))
                }
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient(), clock = { now })
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            now += 60_000 // locally young; server still demands step-up
            val resp = client.purge("vlt_1", PurgeRequest(mode = "all_history"))
            assertEquals(3, resp.deletedVersions)
            assertEquals(2, purgeAttempts)
            assertEquals(1, fake.count("/auth/refresh"))
        } finally {
            client.close()
        }
    }

    @Test
    fun purgeStepUpSurfacesWhenRefreshCannotHelp() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/auth/refresh") -> Reply(200, refreshBody())
                req.path.endsWith("/history/purge") ->
                    Reply(403, errorBody("step_up_required"))
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            val error = assertFailsWith<ApiException> {
                client.purge("vlt_1", PurgeRequest(mode = "all_history"))
            }
            assertEquals("step_up_required", error.code)
            // Exactly one refresh+retry, no loop.
            assertEquals(2, fake.count("/history/purge"))
            assertEquals(1, fake.count("/auth/refresh"))
        } finally {
            client.close()
        }
    }

    @Test
    fun errorDetailsAreParsedAndSanitized() = runBlocking<Unit> {
        val hashA = "a".repeat(64)
        val hashB = "0123456789abcdef".repeat(4)
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/commits") -> Reply(
                    409,
                    errorBody(
                        "missing_blobs",
                        """{"missing":["$hashA","not-a-hash","$hashB","$hashA"]}"""
                    )
                )
                req.path.endsWith("/restore") -> Reply(
                    409,
                    errorBody(
                        "path_conflict",
                        """{"path_hash":"$hashA","conflicting_file_id":"fil_01J"}"""
                    )
                )
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            val missing = assertFailsWith<ApiException> {
                client.commit(
                    "vlt_1",
                    com.rsync.shared.protocol.CommitRequest(
                        "dev_1",
                        listOf(
                            com.rsync.shared.protocol.CommitMutation(
                                op = "upsert", fileId = "fil_1", baseRevision = 0,
                                chunks = listOf(hashA, hashB)
                            )
                        )
                    )
                )
            }
            assertEquals(listOf(hashA, hashB), missing.details?.missingBlobs)
            assertFalse("server text" in missing.message)

            val conflict = assertFailsWith<ApiException> {
                client.restore(
                    "vlt_1", "fil_1",
                    com.rsync.shared.protocol.RestoreRequest(
                        targetVersionId = "ver_1", expectedRevision = 1, deviceId = "dev_1"
                    )
                )
            }
            assertEquals(hashA, conflict.details?.pathHash)
            assertEquals("fil_01J", conflict.details?.conflictingFileId)
        } finally {
            client.close()
        }
    }

    @Test
    fun quotaAndRetryAfterDetailsSurvive() = runBlocking<Unit> {
        var mode = "quota"
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                mode == "quota" -> Reply(
                    413,
                    errorBody(
                        "quota_exceeded",
                        """{"quota_bytes":1000,"used_bytes":990}"""
                    )
                )
                mode == "rate-header" -> Reply(
                    429,
                    errorBody("rate_limited", """{"retry_after":5}"""),
                    headers = mapOf(HttpHeaders.RetryAfter to "17")
                )
                else -> Reply(
                    429,
                    errorBody("rate_limited", """{"retry_after":23}""")
                )
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            val quota = assertFailsWith<ApiException> { client.dashboard() }
            assertEquals(1000L, quota.details?.quotaBytes)
            assertEquals(990L, quota.details?.usedBytes)

            mode = "rate-header"
            val rate = assertFailsWith<ApiException> { client.dashboard() }
            // Retry-After header wins over details.retry_after.
            assertEquals(17L, rate.details?.retryAfterSeconds)

            mode = "rate-details"
            val rate2 = assertFailsWith<ApiException> { client.dashboard() }
            assertEquals(23L, rate2.details?.retryAfterSeconds)
        } finally {
            client.close()
        }
    }

    @Test
    fun sessionRevokedOnRestClearsTokensAndNotifies() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                else -> Reply(401, errorBody("session_revoked"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        var notified = 0
        client.onSessionRevoked = { notified++ }
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            assertEquals("access1", client.tokens.accessToken)
            val error = assertFailsWith<ApiException> { client.dashboard() }
            assertEquals("session_revoked", error.code)
            assertNull(client.tokens.accessToken)
            assertNull(client.tokens.refreshToken)
            assertEquals(1, notified)
        } finally {
            client.close()
        }
    }

    @Test
    fun vaultDeletedNotifiesWithVaultId() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                else -> Reply(410, errorBody("vault_deleted"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        val deleted = mutableListOf<String>()
        client.onVaultDeleted = { deleted += it }
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            val error = assertFailsWith<ApiException> {
                client.changes("vlt_gone", afterCursor = 0)
            }
            assertTrue(error.isVaultDeleted)
            assertEquals(listOf("vlt_gone"), deleted)
            // Login state itself is untouched by a vault deletion.
            assertEquals("access1", client.tokens.accessToken)
        } finally {
            client.close()
        }
    }

    @Test
    fun createVaultOmitsRetentionByDefault() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/vaults") -> Reply(
                    201,
                    """{"id":"vlt_1","name":"n","retention_days":90,"max_versions":7}"""
                )
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        val envelope = KeyEnvelopeDto(
            kdfSalt = "c2FsdA",
            kdfParams = KdfParamsDto(mKib = 65536, t = 3, p = 1),
            wrappedVaultKey = "d3JhcHBlZA",
            wrapNonce = "bm9uY2U",
            keyVersion = 1
        )
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            // Default: deployer defaults apply (server answered 90/7).
            val vault = client.createVault(CreateVaultRequest(name = "n", keyEnvelope = envelope))
            assertEquals(90, vault.retentionDays)
            val defaultBody = fake.requests.last { it.path.endsWith("/vaults") }.body
            assertFalse("retention_days" in defaultBody, defaultBody)
            assertFalse("max_versions" in defaultBody, defaultBody)

            // Explicit policy is sent.
            client.createVault(
                CreateVaultRequest(
                    name = "n", retentionDays = 45, maxVersions = 9, keyEnvelope = envelope
                )
            )
            val explicitBody = fake.requests.last { it.path.endsWith("/vaults") }.body
            assertTrue("\"retention_days\":45" in explicitBody, explicitBody)
            assertTrue("\"max_versions\":9" in explicitBody, explicitBody)

            // Out-of-range explicit values fail locally.
            assertFailsWith<IllegalArgumentException> {
                client.createVault(
                    CreateVaultRequest(name = "n", retentionDays = 0, keyEnvelope = envelope)
                )
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun limitsAlignWithProtocol() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> Reply(200, loginBody())
                req.path.endsWith("/changes") ->
                    Reply(200, """{"latest_cursor":0,"has_more":false,"changes":[]}""")
                req.path.endsWith("/versions") ->
                    Reply(200, """{"file_id":"fil_1","current_version_id":"ver_1","has_more":false,"versions":[]}""")
                req.path.endsWith("/deleted") ->
                    Reply(200, """{"has_more":false,"items":[]}""")
                else -> Reply(404, errorBody("not_found"))
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            // changes: 1..200
            client.changes("vlt_1", afterCursor = 0, limit = 200)
            assertFailsWith<IllegalArgumentException> {
                client.changes("vlt_1", afterCursor = 0, limit = 201)
            }
            // versions: 1..100
            client.versions("vlt_1", "fil_1", limit = 100)
            assertFailsWith<IllegalArgumentException> {
                client.versions("vlt_1", "fil_1", limit = 101)
            }
            // deleted: 1..100 + composite cursor in the query
            client.deleted(
                "vlt_1", beforeDeletedAt = 123456789L, beforeFileId = "fil_9", limit = 100
            )
            val deletedQuery = fake.requests.last { it.path.endsWith("/deleted") }.query
            assertTrue("before_deleted_at=123456789" in deletedQuery, deletedQuery)
            assertTrue("before_file_id=fil_9" in deletedQuery, deletedQuery)
            assertTrue("limit=100" in deletedQuery, deletedQuery)
            assertFailsWith<IllegalArgumentException> {
                client.deleted("vlt_1", limit = 101)
            }
            // Composite cursor halves must come together.
            assertFailsWith<IllegalArgumentException> {
                client.deleted("vlt_1", beforeFileId = "fil_9")
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun serverConfigTtlAndAddressRules() {
        val target = "https://example.com"
        val fetchedAt = 1_000_000L
        // Fresh within TTL for the same address.
        assertTrue(
            isServerConfigFresh(target, fetchedAt, target, fetchedAt + SERVER_CONFIG_TTL_MILLIS - 1)
        )
        // Stale at/after TTL: login/register must refetch.
        assertFalse(
            isServerConfigFresh(target, fetchedAt, target, fetchedAt + SERVER_CONFIG_TTL_MILLIS)
        )
        // Address change always refetches, even inside the TTL.
        assertFalse(
            isServerConfigFresh(target, fetchedAt, "https://other.example.com", fetchedAt + 1)
        )
        // Never fetched / invalidated (fetchedAt = 0 after auth failure).
        assertFalse(isServerConfigFresh(null, 0, target, fetchedAt))
        assertFalse(isServerConfigFresh(target, 0, target, fetchedAt))
        // Clock going backwards is not fresh.
        assertFalse(isServerConfigFresh(target, fetchedAt, target, fetchedAt - 1))
    }
}
