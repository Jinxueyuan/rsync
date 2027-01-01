package com.rsync.shared.network

import com.rsync.shared.apiJson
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Recycle-bin paging cursor and the email recovery endpoints
 * (resend-verification / forgot-password): unauthenticated, generic
 * success, exact wire shapes from the server protocol doc.
 */
class ApiClientTrashEmailTest {

    private data class Recorded(
        val method: HttpMethod,
        val path: String,
        val query: String,
        val auth: String?,
        val body: String?
    )

    private class FakeApi(var handler: (Recorded) -> Pair<Int, String>) {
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
                        (data.body as? TextContent)?.text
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
    }

    private fun authedClient(fake: FakeApi): ApiClient {
        val client = ApiClient("https://example.com", fake.httpClient())
        client.loadTokens(StoredTokens("access-1", "refresh-1", "ses_1", "https://example.com"))
        return client
    }

    @Test
    fun deletedFirstPageHasNoCursor() = runBlocking {
        val fake = FakeApi {
            200 to """{"has_more":true,"items":[{"file_id":"fil_1","last_content_version_id":"ver_1","current_revision":3,"encrypted_path":"enc","encrypted_meta":"meta","ciphertext_bytes":10,"deleted_at":1000}]}"""
        }
        val page = authedClient(fake).deleted("vlt_1")
        assertTrue(page.hasMore)
        assertEquals("fil_1", page.items.single().fileId)
        val req = fake.requests.single()
        assertEquals("/api/v1/vaults/vlt_1/deleted", req.path)
        assertEquals("limit=50", req.query)
        assertEquals("Bearer access-1", req.auth)
    }

    @Test
    fun deletedNextPageSendsCompositeCursor() = runBlocking {
        val fake = FakeApi { 200 to """{"has_more":false,"items":[]}""" }
        authedClient(fake).deleted(
            "vlt_1", beforeDeletedAt = 1000, beforeFileId = "fil_1", limit = 50
        )
        assertEquals(
            "limit=50&before_deleted_at=1000&before_file_id=fil_1",
            fake.requests.single().query
        )
    }

    @Test
    fun deletedRejectsHalfCursorAndOversizeLimit() = runBlocking {
        val fake = FakeApi { 200 to """{"has_more":false,"items":[]}""" }
        val client = authedClient(fake)
        assertFailsWith<IllegalArgumentException> {
            client.deleted("vlt_1", beforeDeletedAt = 1000)
        }
        assertFailsWith<IllegalArgumentException> {
            client.deleted("vlt_1", beforeFileId = "fil_1")
        }
        assertFailsWith<IllegalArgumentException> {
            client.deleted("vlt_1", limit = 101)
        }
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun resendVerificationPostsEmailWithoutAuth() = runBlocking {
        val fake = FakeApi { 200 to """{"status":"ok"}""" }
        // Even with stored tokens, the unauthenticated endpoint must not
        // carry the Authorization header.
        authedClient(fake).resendVerificationEmail("a@example.com")
        val req = fake.requests.single()
        assertEquals(HttpMethod.Post, req.method)
        assertEquals("/api/v1/auth/resend-verification", req.path)
        assertNull(req.auth)
        assertEquals("""{"email":"a@example.com"}""", req.body)
    }

    @Test
    fun forgotPasswordPostsEmailAndTurnstileWithoutAuth() = runBlocking {
        val fake = FakeApi { 200 to """{"status":"ok"}""" }
        authedClient(fake).forgotPassword("a@example.com", "tok-123")
        val req = fake.requests.single()
        assertEquals(HttpMethod.Post, req.method)
        assertEquals("/api/v1/auth/forgot-password", req.path)
        assertNull(req.auth)
        assertEquals(
            """{"email":"a@example.com","turnstile_token":"tok-123"}""",
            req.body
        )
    }

    @Test
    fun emailEndpointsSurfaceRateLimit() = runBlocking {
        val fake = FakeApi {
            429 to """{"error":{"code":"rate_limited","message":"slow down"}}"""
        }
        val e = assertFailsWith<ApiException> {
            authedClient(fake).resendVerificationEmail("a@example.com")
        }
        assertEquals(429, e.status)
        assertEquals("rate_limited", e.code)
    }
}
