package com.rsync.shared.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class ChunkRef(
    val cipherHash: String,
    val plainHash: String
)

private val CHUNKS_JSON = Json { ignoreUnknownKeys = true }

fun encodeChunks(chunks: List<ChunkRef>): String = CHUNKS_JSON.encodeToString(chunks)

fun decodeChunks(text: String): List<ChunkRef> =
    try {
        CHUNKS_JSON.decodeFromString<List<ChunkRef>>(text)
    } catch (_: Exception) {
        emptyList()
    }

/**
 * One tracked file. The unique (vaultId, path) index (schema v3) makes
 * "two states for the same path" impossible at the storage layer; the
 * engine additionally deletes any other fileId's row for a path before
 * upserting (see [SyncDao.upsertStateDedup]) so a remote file replacing
 * a tombstone at the same path cannot trip the index.
 */
@Entity(
    tableName = "local_sync_state",
    indices = [Index(value = ["vaultId", "path"], unique = true)]
)
data class LocalSyncState(
    @PrimaryKey val fileId: String,
    val vaultId: String = "",
    val path: String,
    val revision: Long,
    val versionId: String = "",
    val encryptedPath: String = "",
    val encryptedMeta: String = "",
    val ciphertextBytes: Long = 0,
    val localMtimeMs: Long = 0,
    val localSizeBytes: Long = 0,
    val wholePlainSha256: String = "",
    val chunksJson: String = "[]",
    val isDeleted: Boolean = false,
    val baseContentEncrypted: ByteArray? = null,
    val updatedAt: Long = 0
)

@Entity(tableName = "vault_cursors")
data class VaultCursor(
    @PrimaryKey val vaultId: String,
    val lastCursor: Long = 0,
    val updatedAt: Long = 0
)

/**
 * Projection of [LocalSyncState] without the (up to 1 MiB) encrypted base
 * snapshot blob and chunk list. Listing/counting paths must use this
 * instead of loading every row's blob into memory.
 */
data class LocalSyncStateSummary(
    val fileId: String,
    val vaultId: String = "",
    val path: String,
    val revision: Long = 0,
    val isDeleted: Boolean,
    val localSizeBytes: Long = 0,
    val updatedAt: Long = 0,
    // Whole-file plaintext hash, for directory-rename detection
    // without loading the base-snapshot blob of every missing file.
    val wholePlainSha256: String = ""
)

@Dao
interface SyncDao {
    /**
     * Full rows including base blobs. Prefer [stateSummariesForVault]
     * unless the caller really needs every column.
     */
    @Query("SELECT * FROM local_sync_state WHERE vaultId = :vaultId")
    suspend fun statesForVault(vaultId: String): List<LocalSyncState>

    @Query("SELECT fileId, vaultId, path, revision, isDeleted, localSizeBytes, updatedAt, wholePlainSha256 FROM local_sync_state WHERE vaultId = :vaultId")
    suspend fun stateSummariesForVault(vaultId: String): List<LocalSyncStateSummary>

    /**
     * Rows whose path differs from [path] only by letter case. On a
     * case-insensitive filesystem (default NTFS/APFS) such paths alias
     * the same file, so the engine refuses to create/apply a second
     * one. SQLite lower() folds ASCII only; non-ASCII case variants
     * are not detected here.
     */
    @Query(
        "SELECT fileId, vaultId, path, revision, isDeleted, localSizeBytes, updatedAt, wholePlainSha256 FROM local_sync_state " +
            "WHERE vaultId = :vaultId AND lower(path) = lower(:path) AND path != :path"
    )
    suspend fun caseVariantStates(vaultId: String, path: String): List<LocalSyncStateSummary>

    @Query("SELECT * FROM local_sync_state WHERE fileId = :fileId")
    suspend fun stateFor(fileId: String): LocalSyncState?

    // ORDER BY keeps this deterministic even on a pre-v3 database that
    // still contains duplicate (vaultId, path) rows.
    @Query(
        "SELECT * FROM local_sync_state WHERE vaultId = :vaultId AND path = :path " +
            "ORDER BY revision DESC, updatedAt DESC LIMIT 1"
    )
    suspend fun stateForPath(vaultId: String, path: String): LocalSyncState?

    @Upsert
    suspend fun upsertState(state: LocalSyncState)

    @Query("DELETE FROM local_sync_state WHERE fileId = :fileId")
    suspend fun deleteState(fileId: String)

    @Query(
        "DELETE FROM local_sync_state WHERE vaultId = :vaultId AND path = :path AND fileId != :fileId"
    )
    suspend fun deleteStatesForPathExcept(vaultId: String, path: String, fileId: String)

    /**
     * Upserts [state], first removing any other fileId's row for the
     * same (vaultId, path) in the same transaction, so the unique index
     * can never reject a legitimate path takeover (e.g. a new remote
     * fileId landing where a tombstone for an old fileId sits).
     */
    @Transaction
    suspend fun upsertStateDedup(state: LocalSyncState) {
        deleteStatesForPathExcept(state.vaultId, state.path, state.fileId)
        upsertState(state)
    }

    @Query("SELECT * FROM vault_cursors WHERE vaultId = :vaultId")
    suspend fun cursorFor(vaultId: String): VaultCursor?

    @Upsert
    suspend fun upsertCursor(cursor: VaultCursor)

    /** Monotonic cursor advance: never moves the stored cursor backwards. */
    @Query(
        "INSERT INTO vault_cursors(vaultId, lastCursor, updatedAt) VALUES(:vaultId, :cursor, :updatedAt) " +
            "ON CONFLICT(vaultId) DO UPDATE SET " +
            "lastCursor = MAX(lastCursor, excluded.lastCursor), updatedAt = excluded.updatedAt"
    )
    suspend fun advanceCursor(vaultId: String, cursor: Long, updatedAt: Long)

    /**
     * Records an applied remote change and advances the pull cursor in
     * one transaction: a crash between the two writes can no longer
     * leave the cursor behind an already-applied change (which would
     * re-apply it and could manufacture a spurious conflict copy).
     */
    @Transaction
    suspend fun upsertStateAndAdvanceCursor(state: LocalSyncState, cursor: Long, updatedAt: Long) {
        deleteStatesForPathExcept(state.vaultId, state.path, state.fileId)
        upsertState(state)
        advanceCursor(state.vaultId, cursor, updatedAt)
    }
}

@Database(
    entities = [LocalSyncState::class, VaultCursor::class],
    version = 3,
    exportSchema = false
)
abstract class SyncDatabase : RoomDatabase() {
    abstract fun syncDao(): SyncDao
}

/**
 * v2 -> v3:
 *  - deduplicates local_sync_state on (vaultId, path), keeping the row
 *    with the highest revision (then latest updatedAt, then rowid),
 *    then adds the unique index Room expects for the entity;
 *  - drops pending_transfers, which was write-only dead code (rows were
 *    inserted around a commit and deleted in `finally`, never read for
 *    recovery; startup pull + scan already reconciles an interrupted
 *    commit).
 *
 * Both database factories (desktop/android) register this via
 * `.addMigrations(MIGRATION_2_3)`; destructive fallback remains only
 * for other version jumps.
 */
val MIGRATION_2_3: Migration = object : Migration(2, 3) {
    override fun migrate(connection: SQLiteConnection) {
        val statements = listOf(
            """
            DELETE FROM local_sync_state
            WHERE EXISTS (
                SELECT 1 FROM local_sync_state AS other
                WHERE other.vaultId = local_sync_state.vaultId
                  AND other.path = local_sync_state.path
                  AND (
                      other.revision > local_sync_state.revision
                      OR (other.revision = local_sync_state.revision
                          AND other.updatedAt > local_sync_state.updatedAt)
                      OR (other.revision = local_sync_state.revision
                          AND other.updatedAt = local_sync_state.updatedAt
                          AND other.rowid > local_sync_state.rowid)
                  )
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_local_sync_state_vaultId_path` " +
                "ON `local_sync_state` (`vaultId`, `path`)",
            "DROP TABLE IF EXISTS `pending_transfers`"
        )
        for (sql in statements) {
            connection.prepare(sql).use { it.step() }
        }
    }
}
