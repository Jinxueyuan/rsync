package com.rsync.shared

import com.rsync.shared.app.AppErrorException
import com.rsync.shared.app.AppErrorMapper
import com.rsync.shared.app.AppState
import com.rsync.shared.app.TrashEntry
import com.rsync.shared.app.VaultTrashManager
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.LocalSyncStateSummary
import com.rsync.shared.db.SyncDao
import com.rsync.shared.db.VaultCursor
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.network.StoredTokens
import com.rsync.shared.protocol.VaultDto
import com.rsync.shared.sync.SyncConflictResolver
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VaultTrashManagerTest {

    @OptIn(InternalAPI::class)
    private fun fakeHttpClient(handler: (String) -> Pair<Int, String>): HttpClient {
        val engine = object : HttpClientEngineBase("fake-trash") {
            override val config: HttpClientEngineConfig = HttpClientEngineConfig()
            override val supportedCapabilities: Set<HttpClientEngineCapability<*>> =
                setOf(HttpTimeoutCapability)

            override suspend fun execute(data: HttpRequestData): HttpResponseData {
                val (status, body) = handler(data.url.encodedPath)
                return HttpResponseData(
                    statusCode = HttpStatusCode.fromValue(status),
                    requestTime = GMTDate(),
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    version = HttpProtocolVersion.HTTP_1_1,
                    body = ByteReadChannel(body.encodeToByteArray()),
                    callContext = Job(data.executionContext)
                )
            }
        }
        return HttpClient(engine) {
            install(HttpTimeout)
            install(ContentNegotiation) { json(apiJson) }
        }
    }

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

    @Test
    fun purgeAndEmptyTrashSurfaceStepUpRequiredWithoutRefreshing() = runBlocking {
        var refreshCalls = 0
        var purgeCalls = 0
        val http = fakeHttpClient { path ->
            when {
                path.endsWith("/auth/refresh") -> {
                    refreshCalls++
                    200 to """{"session_id":"ses_1","access_token":"a2","access_expires_in":900,"refresh_token":"r2"}"""
                }
                path.endsWith("/history/purge") -> {
                    purgeCalls++
                    403 to """{"error":{"code":"step_up_required","message":"step-up required"}}"""
                }
                else -> 404 to """{"error":{"code":"not_found"}}"""
            }
        }
        val client = ApiClient("https://example.com", http)
        client.loadTokens(StoredTokens("access1", "refresh1", "ses_1", origin = "https://example.com"))
        try {
            var state = AppState()
            val manager = VaultTrashManager(
                getApi = { client },
                getState = { state },
                update = { block -> state = block(state) },
                withVaultPathKeys = { _, block -> block(ByteArray(32), ByteArray(32)) },
                pullEngineNow = {},
                syncBridgeNow = {},
                refreshVaults = {},
                log = {}
            )

            val purgeErr = assertFailsWith<AppErrorException> {
                manager.purgeHistory(VaultDto(id = "vlt_1", name = "Work"), "all_history", null, null, dryRun = true)
            }
            assertEquals("err_step_up_required", purgeErr.key)
            assertTrue(state.stepUpRequired)
            assertEquals(0, refreshCalls)
            assertEquals(1, purgeCalls)

            state = AppState()
            val emptyErr = assertFailsWith<AppErrorException> {
                manager.emptyTrash("vlt_1")
            }
            assertEquals("err_step_up_required", emptyErr.key)
            assertTrue(state.stepUpRequired)
            assertEquals("vlt_1", state.trashStepUpRetryVaultId)
            assertEquals(0, refreshCalls)
            assertEquals(2, purgeCalls)
        } finally {
            client.close()
        }
    }

    @Test
    fun appErrorMapperHandlesStepUpAndInvalidPassword() {
        assertEquals(
            "err_step_up_required",
            AppErrorMapper.apiErrorKey(ApiException(403, "step_up_required", "step-up"))
        )
        assertEquals(
            "err_step_up_invalid_password",
            AppErrorMapper.apiErrorKey(ApiException(401, "invalid_password", "bad password"))
        )
        assertFalse(
            AppErrorMapper.apiErrorKey(ApiException(401, "invalid_password", "bad password")) == "err_auth_failed"
        )
    }
}
