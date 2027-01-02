package com.rsync.shared

import com.rsync.shared.app.AppState
import com.rsync.shared.app.SafBridgeCoordinator
import com.rsync.shared.app.ServerConfigCoordinator
import com.rsync.shared.app.ServerConfigStatus
import com.rsync.shared.protocol.VaultDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafBridgeCoordinatorTest {

    private class InMemorySecureStore(
        val map: MutableMap<String, String> = mutableMapOf()
    ) : SecureStore {
        override suspend fun put(key: String, value: String) {
            map[key] = value
        }

        override suspend fun get(key: String): String? = map[key]

        override suspend fun remove(key: String) {
            map.remove(key)
        }
    }

    @Test
    fun loadSafFoldersSkipsBlankAndMissingEntries() = runBlocking {
        val secure = InMemorySecureStore(
            mutableMapOf(
                "vault_saf_uri_v1" to "content://tree/primary%3ADocs",
                "vault_saf_uri_v2" to "   "
            )
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var state = AppState()
            val coordinator = SafBridgeCoordinator(
                secure = secure,
                actionScope = scope,
                update = { block -> state = block(state) },
                errorKey = { k, a -> if (a == null) k else "$k:$a" },
                onActivityChanged = {},
                log = {}
            )
            assertEquals("vault_saf_uri_v1", coordinator.safUriKey("v1"))
            val loaded = coordinator.loadSafFolders(listOf("v1", "v2", "v3"))
            assertEquals(mapOf("v1" to "content://tree/primary%3ADocs"), loaded)

            // Desktop createSafBridge returns null; starting is a clean no-op with no error.
            val vault = VaultDto(id = "v1", name = "Docs")
            coordinator.startBridgeIfBound(vault, "content://tree/primary%3ADocs", File("."))
            assertTrue(coordinator.activeVaultIds().isEmpty())
            assertNull(state.error)

            // Lifecycle no-ops must not throw when no bridges are active.
            coordinator.syncNow("v1")
            coordinator.syncAllNow()
            coordinator.stopBridge("v1")
            coordinator.stopAllBridges()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun serverConfigSetBaseUrlResetsOnlyWhenNormalizedAddressChanges() {
        var state = AppState(
            baseUrl = "https://sync.example.com",
            serverConfigBaseUrl = "https://sync.example.com",
            serverConfigStatus = ServerConfigStatus.LOADED,
            turnstileSiteKey = "0x4AAAAAAA_valid_key",
            emailVerificationEnabled = true,
            registrationEnabled = false
        )
        val coordinator = ServerConfigCoordinator(
            isClosed = { false },
            getState = { state },
            update = { block -> state = block(state) }
        )

        // Trailing slash normalizes to the same URL: keep loaded config intact.
        coordinator.setBaseUrl("https://sync.example.com/")
        assertEquals(ServerConfigStatus.LOADED, state.serverConfigStatus)
        assertEquals("0x4AAAAAAA_valid_key", state.turnstileSiteKey)
        assertEquals(true, state.emailVerificationEnabled)
        assertEquals(false, state.registrationEnabled)

        // Switching to another server clears stale site key and resets status to UNKNOWN.
        coordinator.setBaseUrl("https://other.example.com")
        assertEquals(ServerConfigStatus.UNKNOWN, state.serverConfigStatus)
        assertNull(state.turnstileSiteKey)
        assertEquals(false, state.emailVerificationEnabled)
        assertEquals(true, state.registrationEnabled)
    }
}
