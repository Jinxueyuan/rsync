package com.rsync.shared

import com.rsync.shared.app.ServerConfigStatus
import com.rsync.shared.app.TURNSTILE_NOT_CONFIGURED_TOKEN
import com.rsync.shared.app.isValidTurnstileSiteKey
import com.rsync.shared.app.resolveTurnstileToken
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.RegisterOutcome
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
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Embedded-Turnstile plumbing: public-config parsing, the
 * verification_required registration shape, and the submit-token
 * state machine (widget/manual token wins; placeholder only when the
 * server explicitly reported no site key).
 */
class TurnstileConfigTest {

    private data class Recorded(val method: HttpMethod, val path: String, val auth: String?)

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
    }

    @Test
    fun fetchServerConfigParsesSiteKeyAndEmailFlagWithoutAuth() = runBlocking {
        val fake = FakeApi {
            200 to """{"turnstile_site_key":"0x4AAAAAAA_test-key","email_verification_enabled":true}"""
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        client.loadTokens(
            com.rsync.shared.network.StoredTokens(
                "access", "refresh", "ses", "https://example.com"
            )
        )
        val config = client.fetchServerConfig()
        assertEquals("0x4AAAAAAA_test-key", config.turnstileSiteKey)
        assertTrue(config.emailVerificationEnabled)
        assertEquals("/api/v1/config", fake.requests.single().path)
        // Public config must never carry the stored bearer token.
        assertNull(fake.requests.single().auth)
        client.close()
    }

    @Test
    fun fetchServerConfigParsesNullSiteKey() = runBlocking {
        val fake = FakeApi {
            200 to """{"turnstile_site_key":null,"email_verification_enabled":false}"""
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        val config = client.fetchServerConfig()
        assertNull(config.turnstileSiteKey)
        assertFalse(config.emailVerificationEnabled)
        client.close()
    }

    @Test
    fun registerVerificationRequiredStoresNoTokens() = runBlocking {
        val fake = FakeApi { 201 to """{"status":"verification_required"}""" }
        val client = ApiClient("https://example.com", fake.httpClient())
        val outcome = client.register("a@example.com", "pw", "tok", "dev_1", "pc")
        assertEquals(RegisterOutcome.VerificationRequired, outcome)
        assertNull(client.tokens.accessToken)
        assertNull(client.tokens.refreshToken)
        client.close()
    }

    @Test
    fun registerAuthenticatedStillLogsIn() = runBlocking {
        val fake = FakeApi {
            201 to """{"user":{"id":"usr_1","email":"a@example.com","quota_bytes":100},""" +
                """"session_id":"ses_1","access_token":"access1",""" +
                """"access_expires_in":900,"refresh_token":"refresh1"}"""
        }
        val client = ApiClient("https://example.com", fake.httpClient())
        val outcome = client.register("a@example.com", "pw", "tok", "dev_1", "pc")
        assertTrue(outcome is RegisterOutcome.Authenticated)
        assertEquals("access1", client.tokens.accessToken)
        client.close()
    }

    @Test
    fun enteredTokenAlwaysWins() {
        for (status in ServerConfigStatus.entries) {
            assertEquals("real-token", resolveTurnstileToken(" real-token ", status, null))
            assertEquals("real-token", resolveTurnstileToken("real-token", status, "0x4AAAAAAA_key"))
        }
    }

    @Test
    fun placeholderOnlyWhenServerReportedNoSiteKey() {
        assertEquals(
            TURNSTILE_NOT_CONFIGURED_TOKEN,
            resolveTurnstileToken("", ServerConfigStatus.LOADED, null)
        )
        assertEquals(
            TURNSTILE_NOT_CONFIGURED_TOKEN,
            resolveTurnstileToken("  ", ServerConfigStatus.LOADED, " ")
        )
        // A configured site key still demands a real token.
        assertNull(resolveTurnstileToken("", ServerConfigStatus.LOADED, "0x4AAAAAAA_key"))
        // Unknown/loading/failed must never assume Turnstile is off.
        assertNull(resolveTurnstileToken("", ServerConfigStatus.UNKNOWN, null))
        assertNull(resolveTurnstileToken("", ServerConfigStatus.LOADING, null))
        assertNull(resolveTurnstileToken("", ServerConfigStatus.FAILED, null))
    }

    @Test
    fun siteKeyCharsetValidation() {
        assertTrue(isValidTurnstileSiteKey("0x4AAAAAAA_test-key123"))
        assertFalse(isValidTurnstileSiteKey(null))
        assertFalse(isValidTurnstileSiteKey(""))
        assertFalse(isValidTurnstileSiteKey("short"))
        assertFalse(isValidTurnstileSiteKey("key';alert(1);//"))
        assertFalse(isValidTurnstileSiteKey("key with spaces in it"))
    }
}
