package com.rsync.shared

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.db.openSyncDatabase
import com.rsync.shared.network.ApiClient
import com.rsync.shared.protocol.CommitMutation
import com.rsync.shared.protocol.CommitRequest
import com.rsync.shared.protocol.CreateVaultRequest
import com.rsync.shared.protocol.newDeviceId
import com.rsync.shared.sync.SyncEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * Full client core integration test against a running local wrangler dev server.
 * Enabled only when RSYNC_TEST_SERVER is set (e.g. http://127.0.0.1:8787).
 */
class SyncIntegrationTest {

    private fun serverUrl(): String? = System.getenv("RSYNC_TEST_SERVER")

    private suspend fun awaitCondition(timeoutMs: Long = 20_000, check: suspend () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (check()) return true
            delay(150)
        }
        return check()
    }

    @Test
    fun twoDevicesRealTimeSync() = runBlocking {
        val base = serverUrl()?.takeIf { it.isNotBlank() }
        assumeTrue("RSYNC_TEST_SERVER is not set; skipping live integration test", base != null)
        base!!
        E2eeEngine.ensureInitialized()

        val tmpRoot = Files.createTempDirectory("rsync-it-").toFile()
        val email = "client-${System.currentTimeMillis()}-${(1000..9999).random()}@example.com"
        val password = "LoginPassword123!"
        val passphrase = "correct horse battery staple"

        val clientA = ApiClient(base)
        val authA = clientA.register(
            email, password, "dev-bypass", newDeviceId(), "Test Device A", "windows"
        )
        val deviceIdA = newDeviceId()
        // Register returns a session bound to the device id passed in; login again with stable ids.
        clientA.login(email, password, "dev-bypass", deviceIdA, "Test Device A", "windows")

        val vaultKey = E2eeEngine.generateVaultKey()
        val envelope = E2eeEngine.createKeyEnvelope(passphrase, vaultKey)
        val vault = clientA.createVault(CreateVaultRequest("IT Vault", keyEnvelope = envelope))

        val clientB = ApiClient(base)
        val deviceIdB = newDeviceId()
        clientB.login(email, password, "dev-bypass", deviceIdB, "Test Device B", "windows")
        val fetchedEnvelope = clientB.getKeyEnvelope(vault.id).keyEnvelope
        val vaultKeyB = E2eeEngine.unlockVaultKey(passphrase, fetchedEnvelope)
        assertContentEquals(vaultKey, vaultKeyB)

        val dbA = openSyncDatabase(File(tmpRoot, "a.db").absolutePath)
        val dbB = openSyncDatabase(File(tmpRoot, "b.db").absolutePath)
        val rootA = File(tmpRoot, "rootA").apply { mkdirs() }
        val rootB = File(tmpRoot, "rootB").apply { mkdirs() }

        val eventsA = mutableListOf<String>()
        val eventsB = mutableListOf<String>()
        val vaultIdA = vault.id
        val vaultIdB = vault.id
        val engineA = SyncEngine(vault.id, vault.name, rootA, deviceIdA, clientA, dbA, vaultKey, onEvent = { eventsA.add(it) })
        val engineB = SyncEngine(vault.id, vault.name, rootB, deviceIdB, clientB, dbB, vaultKeyB, onEvent = { eventsB.add(it) })
        engineA.start()
        engineB.start()
        delay(600)

        try {
            // 1. Local create on A -> realtime download on B.
            val docsDir = File(rootA, "docs").apply { mkdirs() }
            val helloA = File(docsDir, "hello.txt")
            helloA.writeText("hello realtime sync\n")
            assertTrue(awaitCondition { File(rootB, "docs/hello.txt").exists() && File(rootB, "docs/hello.txt").readText() == "hello realtime sync\n" }, "B receives file created on A; eventsA=$eventsA eventsB=$eventsB")
            assertTrue(awaitCondition { dbA.syncDao().statesForVault(vaultIdA).any { it.path == "docs/hello.txt" && !it.isDeleted } }, "A persisted sync state")

            // 2. Local edit on B -> realtime update on A.
            File(rootB, "docs/hello.txt").writeText("hello edited on B\n")
            assertTrue(awaitCondition { File(rootA, "docs/hello.txt").readText() == "hello edited on B\n" }, "A receives edit from B; eventsB=$eventsB")

            // 3. Multi-chunk file (> 2 MiB) round trip and binary fidelity.
            val big = ByteArray(E2eeEngine.CHUNK_SIZE + 12345) { (it * 31 % 251).toByte() }
            File(rootA, "big.bin").writeBytes(big)
            assertTrue(awaitCondition(timeoutMs = 30_000) { File(rootB, "big.bin").exists() && File(rootB, "big.bin").length() == big.size.toLong() }, "B receives multi-chunk file")
            assertContentEquals(big, File(rootB, "big.bin").readBytes())

            // 4. Three-way text merge: A edits first line, B edits last line.
            File(rootA, "notes.md").writeText("line1\nline2\nline3\n")
            assertTrue(awaitCondition { File(rootB, "notes.md").exists() }, "notes.md synced to B")
            delay(400)
            File(rootA, "notes.md").writeText("line1-A\nline2\nline3\n")
            File(rootB, "notes.md").writeText("line1\nline2\nline3-B\n")
            val merged = "line1-A\nline2\nline3-B\n"
            assertTrue(awaitCondition(timeoutMs = 25_000) {
                File(rootA, "notes.md").exists() && File(rootB, "notes.md").exists() &&
                    File(rootA, "notes.md").readText() == merged &&
                    File(rootB, "notes.md").readText() == merged
            }, "three-way merge converged: A=${File(rootA, "notes.md").takeIf { it.exists() }?.readText()} B=${File(rootB, "notes.md").takeIf { it.exists() }?.readText()}")

            // 5. Delete on B propagates to A.
            File(rootB, "docs/hello.txt").delete()
            assertTrue(awaitCondition { !File(rootA, "docs/hello.txt").exists() }, "delete propagates from B to A")
            assertTrue(awaitCondition { dbB.syncDao().stateForPath(vaultIdB, "docs/hello.txt")?.isDeleted == true }, "B tombstone persisted")

            // 6. Dashboard stats are debounced back to D1 (5s).
            assertTrue(awaitCondition(timeoutMs = 12_000) {
                val dashboard = clientA.dashboard()
                val vaultStats = dashboard.vaults.firstOrNull { it.id == vault.id }
                vaultStats != null && vaultStats.usedBytes > 0
            }, "dashboard shows used bytes after 5s debounce")
        } finally {
            engineA.stop()
            engineB.stop()
            clientA.close()
            clientB.close()
            try {
                clientA.dashboard()
            } catch (_: Exception) {
            }
        }
    }
}
