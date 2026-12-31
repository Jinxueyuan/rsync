package com.rsync.shared.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerUrlTest {

    @Test
    fun httpsRemoteAcceptedAndNormalized() {
        val url = validateServerBaseUrl("  HTTPS://Example.COM:443/  ")
        assertEquals("https://example.com", url.normalizedUrl)
        assertEquals("https://example.com", url.origin)
        assertEquals("example.com", url.host)
        assertNull(url.port)
        assertEquals(443, url.effectivePort)
        assertFalse(url.isLoopback)
    }

    @Test
    fun httpsWithPortAndPathPrefix() {
        val url = validateServerBaseUrl("https://sync.example.com:8443/rsync/")
        assertEquals("https://sync.example.com:8443/rsync", url.normalizedUrl)
        // Origin ignores the path prefix; tokens bind to scheme/host/port.
        assertEquals("https://sync.example.com:8443", url.origin)
        assertEquals(8443, url.port)
    }

    @Test
    fun trailingDotHostNormalized() {
        assertEquals("https://example.com", validateServerBaseUrl("https://example.com./").origin)
    }

    @Test
    fun remoteHttpRejected() {
        for (raw in listOf(
            "http://example.com",
            "http://sync.example.com:8787",
            "http://192.168.1.10:8787",
            "http://10.0.2.2:8787",
            "http://[2001:db8::1]:8787"
        )) {
            val e = assertFailsWith<ServerUrlException>(raw) { validateServerBaseUrl(raw) }
            assertEquals(ServerUrlError.HTTPS_REQUIRED, e.code, raw)
        }
    }

    @Test
    fun loopbackHttpAllowed() {
        assertEquals(
            "http://127.0.0.1:8787",
            validateServerBaseUrl("http://127.0.0.1:8787/").normalizedUrl
        )
        assertEquals(
            "http://localhost:8787",
            validateServerBaseUrl("http://LOCALHOST:8787").normalizedUrl
        )
        val v6 = validateServerBaseUrl("http://[::1]:8787/")
        assertEquals("http://[::1]:8787", v6.normalizedUrl)
        assertTrue(v6.isLoopback)
        // Expanded loopback form canonicalizes to ::1.
        assertEquals(
            "http://[::1]:8787",
            validateServerBaseUrl("http://[0:0:0:0:0:0:0:1]:8787").normalizedUrl
        )
    }

    @Test
    fun invalidUrlsRejected() {
        for (raw in listOf(
            "",
            "   ",
            "example.com",
            "//example.com",
            "https://",
            "https:///path",
            "ftp://example.com",
            "ws://example.com",
            "https://user:pass@example.com",
            "https://example.com?x=1",
            "https://example.com#frag",
            "https://exa mple.com",
            "https://exa_mple.com",
            "https://-example.com",
            "https://example-.com",
            "https://example..com",
            "https://999.1.1.1",
            "https://0177.0.0.1",
            "https://2130706433",
            "https://0x7f000001",
            "https://example.com:0",
            "https://example.com:65536",
            "https://example.com:abc",
            "https://example.com:",
            "https://::1",
            "https://[::1",
            "https://[gggg::1]",
            "https://[1:2:3:4:5:6:7:8:9]",
            "https://example.com//api",
            "https://example.com/../api",
            "https:\\\\example.com"
        )) {
            assertFailsWith<ServerUrlException>(raw) { validateServerBaseUrl(raw) }
        }
    }

    @Test
    fun originComparisonIgnoresDefaultPortAndCase() {
        assertEquals(
            validateServerBaseUrl("https://example.com").origin,
            serverOriginOrNull("https://EXAMPLE.com:443/some/path")
        )
        assertNull(serverOriginOrNull("http://example.com"))
        assertNull(serverOriginOrNull("not a url"))
    }

    @Test
    fun webSocketUrlValidation() {
        val httpsBase = validateServerBaseUrl("https://sync.example.com")
        assertEquals(
            "wss://sync.example.com/api/v1/vaults/vlt_1/ws",
            validateWebSocketUrl(
                "wss://sync.example.com/api/v1/vaults/vlt_1/ws",
                expectedBase = httpsBase
            ).normalizedUrl
        )
        // Plain ws to a remote host is refused.
        val insecure = assertFailsWith<ServerUrlException> {
            validateWebSocketUrl("ws://sync.example.com/api/v1/vaults/vlt_1/ws", httpsBase)
        }
        assertEquals(ServerUrlError.WSS_REQUIRED, insecure.code)
        // wss to a different host must not receive the sync token.
        val mismatch = assertFailsWith<ServerUrlException> {
            validateWebSocketUrl("wss://evil.example.com/api/v1/vaults/vlt_1/ws", httpsBase)
        }
        assertEquals(ServerUrlError.ORIGIN_MISMATCH, mismatch.code)
        // Different port is a different origin too.
        assertFailsWith<ServerUrlException> {
            validateWebSocketUrl("wss://sync.example.com:8443/ws", httpsBase)
        }
    }

    @Test
    fun webSocketLoopbackDevAllowed() {
        val devBase = validateServerBaseUrl("http://127.0.0.1:8787")
        assertEquals(
            "ws://127.0.0.1:8787/api/v1/vaults/vlt_1/ws",
            validateWebSocketUrl("ws://127.0.0.1:8787/api/v1/vaults/vlt_1/ws", devBase).normalizedUrl
        )
        // But the dev base must not be redirected to a remote ws endpoint.
        assertFailsWith<ServerUrlException> {
            validateWebSocketUrl("ws://example.com/ws", devBase)
        }
    }

    @Test
    fun apiClientRejectsRemoteHttpAndNormalizes() {
        assertFailsWith<ServerUrlException> { ApiClient("http://example.com:8787") }
        val client = ApiClient("http://127.0.0.1:8787/")
        try {
            assertEquals("http://127.0.0.1:8787", client.baseUrl)
            assertEquals("http://127.0.0.1:8787", client.origin)
        } finally {
            client.close()
        }
    }

    @Test
    fun tokensBoundToOriginOnLoad() {
        val client = ApiClient("https://sync.example.com")
        try {
            var persisted: StoredTokens? = null
            client.onTokensChanged = { persisted = it }

            // Matching origin: kept.
            client.loadTokens(
                StoredTokens("access", "refresh", "ses_1", origin = "https://sync.example.com")
            )
            assertEquals("access", client.tokens.accessToken)
            assertEquals("https://sync.example.com", client.tokens.origin)

            // Different origin: dropped, and persistence is told to purge.
            client.loadTokens(
                StoredTokens("access", "refresh", "ses_1", origin = "https://other.example.com")
            )
            assertNull(client.tokens.accessToken)
            assertNull(client.tokens.refreshToken)
            assertNull(persisted?.accessToken)
            assertNull(persisted?.origin)

            // No origin recorded: not trusted by the client layer (the
            // controller performs the one-time legacy migration instead).
            client.loadTokens(StoredTokens("access", "refresh", "ses_1", origin = null))
            assertNull(client.tokens.accessToken)
        } finally {
            client.close()
        }
    }
}
