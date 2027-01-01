package com.rsync.shared.network

import com.rsync.shared.apiJson
import com.rsync.shared.protocol.RestoreRequest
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
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P2: server error text is never echoed, access tokens refresh ahead of
 * expiry, refresh is single-flight, and non-idempotent POSTs are not
 * replayed after a 401.
 */
class ApiClientP2Test {

    private data class Recorded(val method: HttpMethod, val path: String, val auth: String?)

    /** Scripted fake engine: handler returns (status, jsonBody). */
    private class FakeApi(
        var handler: suspend (Recorded) -> Pair<Int, String>
    ) {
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
                        data.headers[HttpHeaders.Authorization]
                    )
                    requests += recorded
                    val (status, body) = handler(recorded)
                    return HttpResponseData(
                        statusCode = HttpStatusCode.fromValue(status),
                        requestTime = GMTDate(),
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        version = HttpProtocolVersion.HTTP_1_1,
                        body = ByteReadChannel(body.encodeToByteArray()),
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

    private fun loginBody(expiresIn: Long = 900): String =
        """{"user":{"id":"usr_1","email":"a@example.com","quota_bytes":100},""" +
            """"session_id":"ses_1","access_token":"access1",""" +
            """"access_expires_in":$expiresIn,"refresh_token":"refresh1"}"""

    private fun refreshBody(): String =
        """{"session_id":"ses_1","access_token":"access2",""" +
            """"access_expires_in":900,"refresh_token":"refresh2"}"""

    private fun unauthorizedBody(): String =
        """{"error":{"code":"unauthorized","message":"token expired for /secret/path"}}"""

    @Test
    fun serverErrorTextNotEchoed() = runBlocking<Unit> {
        val fake = FakeApi {
            500 to """{"error":{"code":"internal_error","message":"db exploded: /var/secret token=abc","details":{"path_hash":"deadbeef"}}}"""
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            val error = assertFailsWith<ApiException> { client.dashboard() }
            assertEquals("internal_error", error.code)
            assertFalse("secret" in error.message, error.message)
            assertFalse("deadbeef" in error.message, error.message)
            assertNull(error.details)
        } finally {
            client.close()
        }
        // Unsanitized codes are replaced, unknown codes get a generic message.
        val (code, message) = mapServerError(500, "evil code with spaces/../")
        assertEquals("http_500", code)
        assertFalse("evil" in message)
        val (code2, _) = mapServerError(429, "rate_limited")
        assertEquals("rate_limited", code2)
    }

    @Test
    fun proactiveRefreshBeforeExpiry() = runBlocking<Unit> {
        var now = 1_000_000L
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> 200 to loginBody(expiresIn = 120)
                req.path.endsWith("/auth/refresh") -> 200 to refreshBody()
                req.path.endsWith("/dashboard/vaults") -> {
                    // Only the refreshed token is accepted; a 401 here
                    // would prove the proactive refresh did not happen.
                    if (req.auth == "Bearer access2") 200 to "{}" else 401 to unauthorizedBody()
                }
                else -> 404 to """{"error":{"code":"not_found","message":"x"}}"""
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient(), clock = { now })
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            // Well before expiry: no refresh.
            now += 30_000
            fake.handler = { req ->
                when {
                    req.path.endsWith("/auth/refresh") -> 200 to refreshBody()
                    else -> 200 to "{}"
                }
            }
            client.dashboard()
            assertEquals(0, fake.count("/auth/refresh"))
            // Inside the 60s skew window: refresh first, then request
            // goes out with the new token.
            now += 40_000 // 70s after login, expiry at 120s
            fake.handler = { req ->
                when {
                    req.path.endsWith("/auth/refresh") -> 200 to refreshBody()
                    req.auth == "Bearer access2" -> 200 to "{}"
                    else -> 401 to unauthorizedBody()
                }
            }
            client.dashboard()
            assertEquals(1, fake.count("/auth/refresh"))
            val dashboardAuths = fake.requests
                .filter { it.path.endsWith("/dashboard/vaults") }
                .map { it.auth }
            assertEquals("Bearer access2", dashboardAuths.last())
        } finally {
            client.close()
        }
    }

    @Test
    fun nonIdempotentPostNotReplayedAfter401() = runBlocking<Unit> {
        // Restore has no idempotency key (unlike commit, which the server
        // deduplicates by idempotency_key and ApiClient therefore does
        // replay — see ApiClientHardeningTest), so it must not be resent
        // automatically after a 401 refresh.
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> 200 to loginBody()
                req.path.endsWith("/auth/refresh") -> 200 to refreshBody()
                req.path.endsWith("/restore") ->
                    if (req.auth == "Bearer access2") {
                        200 to """{"file_id":"fil_1","restored_from_version_id":"ver_1",""" +
                            """"new_version_id":"ver_2","new_revision":2,"cursor":1}"""
                    } else {
                        401 to unauthorizedBody()
                    }
                else -> 404 to """{"error":{"code":"not_found","message":"x"}}"""
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            val request = RestoreRequest(
                targetVersionId = "ver_1", expectedRevision = 1, deviceId = "dev_1"
            )
            val error = assertFailsWith<ApiException> {
                client.restore("vlt_1", "fil_1", request)
            }
            assertEquals(401, error.status)
            assertEquals("unauthorized", error.code)
            // Token was refreshed, but the mutation was NOT replayed.
            assertEquals(1, fake.count("/auth/refresh"))
            assertEquals(1, fake.count("/restore"))
            // The caller's next attempt uses the fresh token and succeeds.
            client.restore("vlt_1", "fil_1", request)
            assertEquals(2, fake.count("/restore"))
        } finally {
            client.close()
        }
    }

    @Test
    fun idempotentRequestsReplayedAfter401() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> 200 to loginBody()
                req.path.endsWith("/auth/refresh") -> 200 to refreshBody()
                req.auth == "Bearer access2" -> when {
                    req.path.endsWith("/dashboard/vaults") -> 200 to "{}"
                    req.path.endsWith("/blobs/missing") -> 200 to """{"missing":[]}"""
                    else -> 404 to """{"error":{"code":"not_found","message":"x"}}"""
                }
                else -> 401 to unauthorizedBody()
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            client.dashboard() // GET: refreshed + replayed
            assertEquals(2, fake.count("/dashboard/vaults"))
            // Read-only POST marked idempotent: refreshed + replayed.
            // Expire the token again for this leg.
            var missingAttempts = 0
            fake.handler = { req ->
                when {
                    req.path.endsWith("/auth/refresh") -> 200 to refreshBody()
                    req.path.endsWith("/blobs/missing") -> {
                        missingAttempts++
                        if (missingAttempts == 1) 401 to unauthorizedBody()
                        else 200 to "{\"missing\":[]}"
                    }
                    else -> 404 to "{\"error\":{\"code\":\"not_found\",\"message\":\"x\"}}"
                }
            }
            client.missingBlobs("vlt_1", listOf("a".repeat(64)))
            assertEquals(2, fake.count("/blobs/missing"))
        } finally {
            client.close()
        }
    }

    @Test
    fun forceRefreshCoalescesConcurrentCallers() = runBlocking<Unit> {
        val fake = FakeApi { req ->
            when {
                req.path.endsWith("/auth/login") -> 200 to loginBody()
                req.path.endsWith("/auth/refresh") -> {
                    delay(150) // hold the rotation open so callers overlap
                    200 to refreshBody()
                }
                else -> 404 to """{"error":{"code":"not_found","message":"x"}}"""
            }
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "turnstile", "dev_1", "pc")
            coroutineScope {
                val first = async { client.forceRefresh() }
                val second = async { client.forceRefresh() }
                assertEquals("access2", first.await().accessToken)
                assertEquals("access2", second.await().accessToken)
            }
            assertEquals(1, fake.count("/auth/refresh"), "one rotation for both callers")
            assertTrue(client.tokens.accessToken == "access2")
        } finally {
            client.close()
        }
    }
}
