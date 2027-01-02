package com.rsync.shared.app

import com.rsync.shared.SecureStore
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.StoredTokens
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthSessionCoordinatorTest {

    private class MemorySecureStore : SecureStore {
        val data = mutableMapOf<String, String>()
        override suspend fun put(key: String, value: String) {
            data[key] = value
        }
        override suspend fun get(key: String): String? = data[key]
        override suspend fun remove(key: String) {
            data.remove(key)
        }
    }

    private fun startFakeAuthServer(
        recordedPaths: MutableList<String>,
        handler: (path: String) -> Pair<Int, String>
    ): Pair<HttpServer, ApiClient> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.use { it.readBytes() }
            val path = ex.requestURI.path
            recordedPaths += path
            val (code, body) = handler(path)
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        return server to ApiClient(baseUrl)
    }

    @Test
    fun resendVerificationEmailRejectsBlankInput() = runTest {
        val secure = MemorySecureStore()
        var state = AppState()
        val coordinator = AuthSessionCoordinator(
            secure = secure,
            getApi = { null },
            getState = { state },
            update = { state = it(state) },
            ensureClient = { error("should not be called") },
            resolveSubmitTurnstileToken = { it },
            invalidateServerConfigAfterAuthFailure = {},
            flushTokenPersistence = {},
            accountScopeFor = { email, origin -> "$origin|$email" },
            clearAccountKeysIfChanged = { _, _ -> },
            onSessionEstablished = { _, _ -> },
            refreshVaults = {},
            refreshBackgroundServiceIfEnabled = {},
            log = {}
        )

        val ex = assertFailsWith<AppErrorException> {
            coordinator.resendVerificationEmail("   ")
        }
        assertEquals("err_email_required", ex.message)
    }

    @Test
    fun registerVerificationRequiredStoresEmailAndSetsAuthNotice() = runTest {
        val secure = MemorySecureStore()
        var state = AppState()
        val paths = CopyOnWriteArrayList<String>()
        val (server, client) = startFakeAuthServer(paths) {
            202 to """{"status":"verification_required"}"""
        }
        try {
            val coordinator = AuthSessionCoordinator(
                secure = secure,
                getApi = { client },
                getState = { state },
                update = { state = it(state) },
                ensureClient = { client },
                resolveSubmitTurnstileToken = { "tok" },
                invalidateServerConfigAfterAuthFailure = {},
                flushTokenPersistence = {},
                accountScopeFor = { email, origin -> "$origin|$email" },
                clearAccountKeysIfChanged = { _, _ -> },
                onSessionEstablished = { _, _ -> error("must not establish session") },
                refreshVaults = { error("must not refresh vaults") },
                refreshBackgroundServiceIfEnabled = {},
                log = {}
            )

            coordinator.register("alice@example.com", "super-secret", "", "TestBox")

            assertTrue(paths.any { it.endsWith("/auth/register") })
            assertEquals("alice@example.com", secure.get("email"))
            assertEquals(client.baseUrl, secure.get("base_url"))
            assertEquals("auth_verification_required", state.authNotice)
            assertEquals("alice@example.com", state.email)
            assertEquals(AppPhase.AUTH, state.phase)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun loginSwitchesAccountScopeAndEntersVaultsPhase() = runTest {
        val secure = MemorySecureStore()
        val paths = CopyOnWriteArrayList<String>()
        val (server, client) = startFakeAuthServer(paths) {
            200 to """
                {
                  "access_token":"acc-1",
                  "refresh_token":"ref-1",
                  "expires_in":3600,
                  "session_id":"sess-1",
                  "user":{"id":"usr-42","email":"bob@example.com","quota_bytes":1073741824}
                }
            """.trimIndent()
        }
        try {
            secure.put("email", "old@example.com")
            secure.put("token_origin", client.origin)

            var state = AppState(phase = AppPhase.AUTH, quotaExceeded = true, stepUpRequired = true)
            var clearedPair: Pair<String?, String?>? = null
            var establishedUser: String? = null
            var refreshedVaults = false
            var bgRefreshed = false

            val coordinator = AuthSessionCoordinator(
                secure = secure,
                getApi = { client },
                getState = { state },
                update = { state = it(state) },
                ensureClient = { client },
                resolveSubmitTurnstileToken = { "tok" },
                invalidateServerConfigAfterAuthFailure = {},
                flushTokenPersistence = {},
                accountScopeFor = { email, origin ->
                    if (email.isBlank() || origin.isBlank()) null else "$origin|$email"
                },
                clearAccountKeysIfChanged = { prev, next -> clearedPair = prev to next },
                onSessionEstablished = { uid, _ -> establishedUser = uid },
                refreshVaults = { refreshedVaults = true },
                refreshBackgroundServiceIfEnabled = { bgRefreshed = true },
                log = {}
            )

            coordinator.login("bob@example.com", "super-secret", "", "TestBox")

            assertTrue(paths.any { it.endsWith("/auth/login") })
            assertEquals("${client.origin}|old@example.com", clearedPair?.first)
            assertEquals("${client.origin}|bob@example.com", clearedPair?.second)
            assertEquals("usr-42", establishedUser)
            assertTrue(refreshedVaults)
            assertTrue(bgRefreshed)
            assertEquals(AppPhase.VAULTS, state.phase)
            assertEquals(MainTab.SPACES, state.selectedTab)
            assertFalse(state.stepUpRequired)
            assertFalse(state.quotaExceeded)
            assertEquals("bob@example.com", state.email)
            assertEquals("usr-42", state.userId)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun silentSessionsRefreshHonorsDebounceWindow() = runTest {
        val secure = MemorySecureStore()
        var now = 10_000L
        val paths = CopyOnWriteArrayList<String>()
        val (server, client) = startFakeAuthServer(paths) {
            200 to """{"sessions":[]}"""
        }
        try {
            client.loadTokens(
                StoredTokens(
                    accessToken = "acc-1",
                    refreshToken = "ref-1",
                    sessionId = "sess-1",
                    origin = client.origin
                )
            )
            var state = AppState()
            val coordinator = AuthSessionCoordinator(
                secure = secure,
                getApi = { client },
                getState = { state },
                update = { state = it(state) },
                ensureClient = { client },
                resolveSubmitTurnstileToken = { it },
                invalidateServerConfigAfterAuthFailure = {},
                flushTokenPersistence = {},
                accountScopeFor = { _, _ -> null },
                clearAccountKeysIfChanged = { _, _ -> },
                onSessionEstablished = { _, _ -> },
                refreshVaults = {},
                refreshBackgroundServiceIfEnabled = {},
                log = {},
                nowMillis = { now },
                silentRefreshDebounceMs = 5_000L
            )

            assertFalse(coordinator.shouldSkipSilentSessionsRefresh(silent = true))
            coordinator.loadSessions()
            assertTrue(paths.any { it.endsWith("/auth/sessions") })
            now += 2_000L
            assertTrue(coordinator.shouldSkipSilentSessionsRefresh(silent = true))
            assertFalse(coordinator.shouldSkipSilentSessionsRefresh(silent = false))
            now += 4_000L
            assertFalse(coordinator.shouldSkipSilentSessionsRefresh(silent = true))
        } finally {
            client.close()
            server.stop(0)
        }
    }
}
