package com.rsync.shared.app

import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.StoredTokens
import com.rsync.shared.protocol.VaultDto
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultKeyOperationsCoordinatorTest {

    private fun sampleVault(id: String = "v1", name: String = "Work"): VaultDto = VaultDto(
        id = id,
        name = name,
        retentionDays = 30,
        maxVersions = 20,
        usedBytes = 0L,
        fileCount = 0,
        createdAt = 1_700_000_000_000L
    )

    private fun startFakeVaultServer(
        recordedBodies: MutableList<String>,
        handler: (path: String, body: String) -> Pair<Int, String>
    ): Pair<HttpServer, ApiClient> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body = ex.requestBody.use { it.readBytes() }.decodeToString()
            recordedBodies += body
            val (code, respBody) = handler(ex.requestURI.path, body)
            val bytes = respBody.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val client = ApiClient("http://127.0.0.1:${server.address.port}")
        client.loadTokens(
            StoredTokens(
                accessToken = "acc-1",
                refreshToken = "ref-1",
                sessionId = "sess-1",
                origin = client.origin
            )
        )
        return server to client
    }

    @Test
    fun createVaultRejectsShortPassphrase() = runTest {
        var state = AppState()
        val coordinator = VaultKeyOperationsCoordinator(
            getApi = { null },
            getState = { state },
            update = { state = it(state) },
            keyEnvelopeService = { error("should not be called") },
            getInMemoryVaultKey = { null },
            storeVaultKey = { _, _ -> },
            loadVaultKey = { null },
            noteVaultKeyInfo = { _, _, _ -> },
            clearPauseForExplicitOpen = {},
            openVaultInternal = { _, _, _ -> },
            isVaultEngineRunning = { false },
            refreshVaults = {},
            errorKey = { k, _ -> k },
            log = {}
        )

        val ex = assertFailsWith<AppErrorException> {
            coordinator.createVault("Notes", "short")
        }
        assertEquals("err_passphrase_too_short", ex.message)
    }

    @Test
    fun acknowledgeRecoveryKeyClearsOnlyMatchingVault() {
        var state = AppState(
            pendingRecoveryKey = PendingRecoveryKey(
                vaultId = "v1",
                displayKey = "AAAA-BBBB",
                enrolled = true,
                keyVersion = 1
            )
        )
        val coordinator = VaultKeyOperationsCoordinator(
            getApi = { null },
            getState = { state },
            update = { state = it(state) },
            keyEnvelopeService = { error("unused") },
            getInMemoryVaultKey = { null },
            storeVaultKey = { _, _ -> },
            loadVaultKey = { null },
            noteVaultKeyInfo = { _, _, _ -> },
            clearPauseForExplicitOpen = {},
            openVaultInternal = { _, _, _ -> },
            isVaultEngineRunning = { false },
            refreshVaults = {},
            errorKey = { k, _ -> k },
            log = {}
        )

        coordinator.acknowledgeRecoveryKey("other")
        assertNotNull(state.pendingRecoveryKey)

        coordinator.acknowledgeRecoveryKey("v1")
        assertNull(state.pendingRecoveryKey)
    }

    @Test
    fun updatePolicyPatchesVaultAndRefreshesList() = runTest {
        val vault = sampleVault(id = "v1", name = "Docs")
        val bodies = CopyOnWriteArrayList<String>()
        val (server, client) = startFakeVaultServer(bodies) { _, _ ->
            200 to """
                {
                  "id":"v1","name":"Docs","retention_days":90,"max_versions":50,
                  "used_bytes":0,"file_count":0,"created_at":1700000000000
                }
            """.trimIndent()
        }
        try {
            var state = AppState(vaults = listOf(vault))
            var refreshed = false
            val coordinator = VaultKeyOperationsCoordinator(
                getApi = { client },
                getState = { state },
                update = { state = it(state) },
                keyEnvelopeService = { error("unused") },
                getInMemoryVaultKey = { null },
                storeVaultKey = { _, _ -> },
                loadVaultKey = { null },
                noteVaultKeyInfo = { _, _, _ -> },
                clearPauseForExplicitOpen = {},
                openVaultInternal = { _, _, _ -> },
                isVaultEngineRunning = { false },
                refreshVaults = { refreshed = true },
                errorKey = { k, _ -> k },
                log = {}
            )

            coordinator.updatePolicy(vault, retentionDays = 90, maxVersions = 50)

            assertTrue(refreshed)
            assertTrue(bodies.single().contains("\"retention_days\":90"))
            assertTrue(bodies.single().contains("\"max_versions\":50"))
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun renameVaultRestartsRunningEngineWithoutNavigatingToSync() = runTest {
        val vault = sampleVault(id = "v1", name = "OldName")
        val renamed = sampleVault(id = "v1", name = "NewName")
        val bodies = CopyOnWriteArrayList<String>()
        val (server, client) = startFakeVaultServer(bodies) { _, _ ->
            200 to """
                {
                  "id":"v1","name":"NewName","retention_days":30,"max_versions":20,
                  "used_bytes":0,"file_count":0,"created_at":1700000000000
                }
            """.trimIndent()
        }
        try {
            var state = AppState(vaults = listOf(vault))
            var reopenedVault: VaultDto? = null
            var reopenedNavigateToSync: Boolean? = null
            val coordinator = VaultKeyOperationsCoordinator(
                getApi = { client },
                getState = { state },
                update = { state = it(state) },
                keyEnvelopeService = { error("unused") },
                getInMemoryVaultKey = { ByteArray(32) { 7 } },
                storeVaultKey = { _, _ -> },
                loadVaultKey = { null },
                noteVaultKeyInfo = { _, _, _ -> },
                clearPauseForExplicitOpen = {},
                openVaultInternal = { v, _, nav ->
                    reopenedVault = v
                    reopenedNavigateToSync = nav
                },
                isVaultEngineRunning = { true },
                refreshVaults = { state = state.copy(vaults = listOf(renamed)) },
                errorKey = { k, _ -> k },
                log = {}
            )

            coordinator.renameVault(vault, "NewName")

            assertEquals("NewName", reopenedVault?.name)
            assertEquals(false, reopenedNavigateToSync)
            assertTrue(bodies.single().contains("\"name\":\"NewName\""))
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun changePassphraseRejectsShortNewPassphrase() = runTest {
        var state = AppState()
        val coordinator = VaultKeyOperationsCoordinator(
            getApi = { null },
            getState = { state },
            update = { state = it(state) },
            keyEnvelopeService = { error("unused") },
            getInMemoryVaultKey = { null },
            storeVaultKey = { _, _ -> },
            loadVaultKey = { null },
            noteVaultKeyInfo = { _, _, _ -> },
            clearPauseForExplicitOpen = {},
            openVaultInternal = { _, _, _ -> },
            isVaultEngineRunning = { false },
            refreshVaults = {},
            errorKey = { k, _ -> k },
            log = {}
        )

        val ex = assertFailsWith<AppErrorException> {
            coordinator.changePassphrase("v1", "old-passphrase", "1234567", null)
        }
        assertEquals("err_passphrase_too_short", ex.message)
    }
}
