package com.rsync.shared

import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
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
import io.ktor.http.ContentType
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
import kotlin.test.assertTrue

/**
 * Regressions from the 2027-01-01 live-server test against the deployed
 * instance: desktop platform enum, Turnstile 403 wording, and the
 * registration_enabled config flag.
 */
class LiveTestFindingsTest {

    private data class Recorded(val method: HttpMethod, val path: String, val body: String)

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
                        (data.body as? TextContent)?.text ?: ""
                    )
                    requests += recorded
                    val (status, body) = handler(recorded)
                    return HttpResponseData(
                        statusCode = HttpStatusCode.fromValue(status),
                        requestTime = GMTDate(),
                        headers = headersOf(
                            HttpHeaders.ContentType,
                            ContentType.Application.Json.toString()
                        ),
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

    private fun errorBody(code: String): String =
        """{"error":{"code":"$code","message":"server text must not echo"}}"""

    @Test
    fun authPlatformMappingCoversAllLocalPlatforms() {
        assertEquals("android", authPlatformFor("android"))
        assertEquals("windows", authPlatformFor("windows"))
        // Native desktop terminals: `web` would be barred from the data
        // plane, raw OS names are rejected by the server enum.
        assertEquals("windows", authPlatformFor("macos"))
        assertEquals("windows", authPlatformFor("linux"))
        assertEquals("windows", authPlatformFor("desktop"))
        assertEquals("windows", authPlatformFor(""))
        assertEquals("windows", authPlatformFor("freebsd"))
        assertEquals("web", authPlatformFor("web"))
        assertEquals("android", authPlatformFor("Android"))
    }

    @Test
    fun loginSendsMappedPlatformOnWire() = runBlocking<Unit> {
        val fake = FakeApi {
            200 to """{"user":{"id":"usr_1","email":"a@example.com","quota_bytes":100},""" +
                """"session_id":"ses_1","access_token":"access1",""" +
                """"access_expires_in":900,"refresh_token":"refresh1"}"""
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            client.login("a@example.com", "pw", "tok", "dev_1", "rsync macos", platform = "macos")
            val body = fake.requests.single().body
            assertTrue(""""platform":"windows"""" in body, body)
            assertFalse("macos" in body.substringAfter("platform"), body)
        } finally {
            client.close()
        }
    }

    @Test
    fun fetchServerConfigParsesRegistrationEnabled() = runBlocking<Unit> {
        val fake = FakeApi {
            200 to """{"turnstile_site_key":"0x4AAAAAAA_test-key",""" +
                """"email_verification_enabled":true,"registration_enabled":false}"""
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            val config = client.fetchServerConfig()
            assertFalse(config.registrationEnabled)
            assertTrue(config.emailVerificationEnabled)
        } finally {
            client.close()
        }
    }

    @Test
    fun fetchServerConfigDefaultsRegistrationEnabledForOlderServers() = runBlocking<Unit> {
        val fake = FakeApi {
            200 to """{"turnstile_site_key":null,"email_verification_enabled":false}"""
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            assertTrue(client.fetchServerConfig().registrationEnabled)
        } finally {
            client.close()
        }
    }

    @Test
    fun loginTurnstile403GetsActionableCodeAndMessage() = runBlocking<Unit> {
        val fake = FakeApi { 403 to errorBody("forbidden") }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            val error = assertFailsWith<ApiException> {
                client.login("a@example.com", "pw", "bad-token", "dev_1", "pc")
            }
            assertEquals(403, error.status)
            assertEquals("turnstile_failed", error.code)
            assertTrue("人机验证未通过" in error.message, error.message)
        } finally {
            client.close()
        }
    }

    @Test
    fun registerTurnstile403AndRegistrationClosedAreDistinct() = runBlocking<Unit> {
        val fake = FakeApi { 403 to errorBody("forbidden") }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            val turnstile = assertFailsWith<ApiException> {
                client.register("a@example.com", "pw", "bad-token", "dev_1", "pc")
            }
            assertEquals("turnstile_failed", turnstile.code)

            fake.handler = { 403 to errorBody("registration_closed") }
            val closed = assertFailsWith<ApiException> {
                client.register("a@example.com", "pw", "tok", "dev_1", "pc")
            }
            assertEquals("registration_closed", closed.code)
            assertTrue("未开放注册" in closed.message, closed.message)
        } finally {
            client.close()
        }
    }

    @Test
    fun otherAuth403sKeepTheirSemantics() = runBlocking<Unit> {
        val fake = FakeApi { 403 to errorBody("email_not_verified") }
        val client = ApiClient("https://example.com", fake.httpClient())
        try {
            val unverified = assertFailsWith<ApiException> {
                client.login("a@example.com", "pw", "tok", "dev_1", "pc")
            }
            assertEquals("email_not_verified", unverified.code)
            assertFalse("人机验证" in unverified.message, unverified.message)

            // Resend-verification is not Turnstile-gated: a generic 403
            // there must not be mislabeled as a verification failure.
            fake.handler = { 403 to errorBody("forbidden") }
            val resend = assertFailsWith<ApiException> {
                client.resendVerificationEmail("a@example.com")
            }
            assertEquals("forbidden", resend.code)
            assertFalse("人机验证" in resend.message, resend.message)
        } finally {
            client.close()
        }
    }
}
