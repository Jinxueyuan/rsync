package com.rsync.shared.app

import com.rsync.shared.SecureStore
import com.rsync.shared.network.ApiClient
import kotlinx.coroutines.test.runTest
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AppBootstrapCoordinatorTest {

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

    @Test
    fun initializeWithoutTokensLoadsPreferencesAndStaysInAuth() = runTest {
        val secure = MemorySecureStore()
        secure.put("language", "en")
        secure.put("background_sync_enabled", "1")
        secure.put("boot_start_enabled", "1")

        var api: ApiClient? = null
        var state = AppState()
        var mirroredPaused: Boolean? = null
        val coordinator = AppBootstrapCoordinator(
            secure = secure,
            isClosed = { false },
            getApi = { api },
            setApi = { api = it },
            getState = { state },
            update = { state = it(state) },
            ensureDatabaseOpen = {},
            stopAllBridges = {},
            stopAllEngines = {},
            clearInMemoryVaultKeys = {},
            wireClient = { it },
            clearPersistedTokens = {},
            accountScopeFor = { _, _ -> null },
            getAccountScope = { null },
            setAccountScope = {},
            getUserId = { null },
            setUserId = {},
            clearStoredVaultKeys = { _, _ -> },
            loadUnlockedVaultIds = { emptySet() },
            migrateLegacyVaultKeys = {},
            loadSafFolders = { emptyMap() },
            resetSessionRevokedHandling = {},
            notifyBackgroundSettings = { mirroredPaused = it },
            initE2ee = {}
        )

        try {
            coordinator.initialize()

            assertTrue(coordinator.isInitializedOnce())
            assertEquals(AppPhase.AUTH, state.phase)
            assertEquals("en", state.language)
            assertTrue(state.backgroundSyncEnabled)
            assertTrue(state.bootStartEnabled)
            assertFalse(state.offline)
            assertNotNull(secure.get("device_id"))
            assertEquals(true, mirroredPaused)
        } finally {
            api?.close()
        }
    }

    @Test
    fun initializeWithRemoteHttpUrlClearsTokensAndReportsHttpsRequired() = runTest {
        val secure = MemorySecureStore()
        secure.put("base_url", "http://remote.example.com")
        secure.put("access_token", "acc-stale")
        secure.put("refresh_token", "ref-stale")

        var api: ApiClient? = null
        var state = AppState()
        var tokensCleared = false
        val coordinator = AppBootstrapCoordinator(
            secure = secure,
            isClosed = { false },
            getApi = { api },
            setApi = { api = it },
            getState = { state },
            update = { state = it(state) },
            ensureDatabaseOpen = {},
            stopAllBridges = {},
            stopAllEngines = {},
            clearInMemoryVaultKeys = {},
            wireClient = { it },
            clearPersistedTokens = { tokensCleared = true },
            accountScopeFor = { _, _ -> null },
            getAccountScope = { null },
            setAccountScope = {},
            getUserId = { null },
            setUserId = {},
            clearStoredVaultKeys = { _, _ -> },
            loadUnlockedVaultIds = { emptySet() },
            migrateLegacyVaultKeys = {},
            loadSafFolders = { emptyMap() },
            resetSessionRevokedHandling = {},
            notifyBackgroundSettings = {},
            initE2ee = {}
        )

        coordinator.initialize()

        assertTrue(tokensCleared)
        assertEquals(AppPhase.AUTH, state.phase)
        assertEquals("server_url_https_required", state.error)
        assertFalse(state.offline)
    }

    @Test
    fun initializeWithUnreachableServerEntersOfflineAndPreservesTokens() = runTest {
        // Reserve an unused loopback port and close it immediately so connect fails fast.
        val closedPort = ServerSocket(0).use { it.localPort }
        val secure = MemorySecureStore()
        secure.put("base_url", "http://127.0.0.1:$closedPort")
        secure.put("email", "user@example.com")
        secure.put("access_token", "acc-valid")
        secure.put("refresh_token", "ref-valid")
        secure.put("token_origin", "http://127.0.0.1:$closedPort")

        var api: ApiClient? = null
        var state = AppState()
        var tokensCleared = false
        var scope: String? = null
        var userId: String? = null
        val coordinator = AppBootstrapCoordinator(
            secure = secure,
            isClosed = { false },
            getApi = { api },
            setApi = { api = it },
            getState = { state },
            update = { state = it(state) },
            ensureDatabaseOpen = {},
            stopAllBridges = {},
            stopAllEngines = {},
            clearInMemoryVaultKeys = {},
            wireClient = { it },
            clearPersistedTokens = { tokensCleared = true },
            accountScopeFor = { email, origin -> "$origin|$email" },
            getAccountScope = { scope },
            setAccountScope = { scope = it },
            getUserId = { userId },
            setUserId = { userId = it },
            clearStoredVaultKeys = { _, _ -> },
            loadUnlockedVaultIds = { setOf("v1") },
            migrateLegacyVaultKeys = {},
            loadSafFolders = { emptyMap() },
            resetSessionRevokedHandling = {},
            notifyBackgroundSettings = {},
            initE2ee = {}
        )

        try {
            coordinator.initialize()

            assertFalse(tokensCleared)
            assertEquals(AppPhase.AUTH, state.phase)
            assertTrue(state.offline)
            assertEquals("err_offline", state.error)
            assertEquals(setOf("v1"), state.unlockedVaultIds)
        } finally {
            api?.close()
        }
    }
}
