package com.rsync.shared

import com.rsync.shared.app.AppErrorException
import com.rsync.shared.app.AppState
import com.rsync.shared.app.TrashEntry
import com.rsync.shared.app.VaultTrashManager
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.LocalSyncStateSummary
import com.rsync.shared.db.SyncDao
import com.rsync.shared.db.VaultCursor
import com.rsync.shared.protocol.VaultDto
import com.rsync.shared.sync.SyncConflictResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VaultTrashManagerTest {

    @Test
    fun trashOperationsRejectWhenLoggedOut() = runBlocking {
        var state = AppState(
            deletedVaultIds = setOf("v-deleted"),
            trashVaultId = "v1",
            trashItems = listOf(
                TrashEntry(
                    fileId = "f1",
                    path = "notes.md",
                    lastContentVersionId = "ver1",
                    currentRevision = 2,
                    ciphertextBytes = 128,
                    deletedAt = 1_700_000_000L
                )
            )
        )
        val manager = VaultTrashManager(
            getApi = { null },
            getState = { state },
            update = { block -> state = block(state) },
            withVaultPathKeys = { _, block -> block(ByteArray(32), ByteArray(32)) },
            pullEngineNow = {},
            syncBridgeNow = {},
            refreshVaults = {},
            log = {}
        )

        assertEquals(
            "err_not_logged_in",
            assertFailsWith<AppErrorException> {
                manager.purgeHistory(VaultDto(id = "v1", name = "Work"), "older_than", 7, null, true)
            }.key
        )
        assertEquals(
            "err_not_logged_in",
            assertFailsWith<AppErrorException> {
                manager.loadTrash("v1", append = false)
            }.key
        )
        assertEquals(
            "err_not_logged_in",
            assertFailsWith<AppErrorException> {
                manager.restoreTrashItem("v1", "f1", null)
            }.key
        )
        assertEquals(
            "err_not_logged_in",
            assertFailsWith<AppErrorException> {
                manager.emptyTrash("v1")
            }.key
        )
    }

    @Test
    fun conflictResolverRethrowsCancellationExceptionInsteadOfSwallowing() = runBlocking {
        val tmpDir = Files.createTempDirectory("rsync-conflict-cancel").toFile()
        val events = mutableListOf<String>()
        val noOpDao = object : SyncDao {
            override suspend fun statesForVault(vaultId: String): List<LocalSyncState> = emptyList()
            override suspend fun stateSummariesForVault(vaultId: String): List<LocalSyncStateSummary> = emptyList()
            override suspend fun caseVariantStates(vaultId: String, path: String): List<LocalSyncStateSummary> = emptyList()
            override suspend fun stateFor(fileId: String): LocalSyncState? = null
            override suspend fun stateForPath(vaultId: String, path: String): LocalSyncState? = null
            override suspend fun upsertState(state: LocalSyncState) {}
            override suspend fun deleteState(fileId: String) {}
            override suspend fun deleteStatesForPathExcept(vaultId: String, path: String, fileId: String) {}
            override suspend fun cursorFor(vaultId: String): VaultCursor? = null
            override suspend fun upsertCursor(cursor: VaultCursor) {}
            override suspend fun advanceCursor(vaultId: String, cursor: Long, updatedAt: Long) {}
        }
        try {
            val resolver = SyncConflictResolver(
                vaultId = "v1",
                deviceId = "dev1",
                contentKey = ByteArray(32),
                dao = noOpDao,
                fileFor = { rel -> File(tmpDir, rel) },
                suppress = {},
                writeAtomic = { _, target, bytes ->
                    target.parentFile?.mkdirs()
                    target.writeBytes(bytes)
                },
                writeAtomicFromFile = { _, target, src, _ ->
                    target.parentFile?.mkdirs()
                    src.copyTo(target, overwrite = true)
                },
                pullChanges = {},
                upsertLocal = { _, _ -> throw CancellationException("engine stopping") },
                onEvent = { events.add(it) }
            )

            assertFailsWith<CancellationException> {
                resolver.saveConflictCopy("doc.txt", "local edit".encodeToByteArray())
            }
            assertTrue(events.none { it.startsWith("conflict_upload_failed:") })

            val srcFile = File(tmpDir, "snap.tmp").apply { writeText("large local edit") }
            assertFailsWith<CancellationException> {
                resolver.saveConflictCopyFromFile("doc.txt", srcFile)
            }
            assertTrue(events.none { it.startsWith("conflict_upload_failed:") })
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
