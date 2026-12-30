package com.rsync.shared.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class ChunkRef(
    val cipherHash: String,
    val plainHash: String
)

fun encodeChunks(chunks: List<ChunkRef>): String = Json.encodeToString(chunks)

fun decodeChunks(text: String): List<ChunkRef> =
    try {
        Json { ignoreUnknownKeys = true }.decodeFromString<List<ChunkRef>>(text)
    } catch (_: Exception) {
        emptyList()
    }

@Entity(tableName = "local_sync_state")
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

@Entity(tableName = "pending_transfers")
data class PendingTransfer(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String, // local_change | remote_change | delete | restore
    val vaultId: String,
    val fileId: String,
    val path: String = "",
    val attempts: Int = 0,
    val createdAt: Long = 0
)

@Entity(tableName = "vault_cursors")
data class VaultCursor(
    @PrimaryKey val vaultId: String,
    val lastCursor: Long = 0,
    val updatedAt: Long = 0
)

@Dao
interface SyncDao {
    @Query("SELECT * FROM local_sync_state WHERE vaultId = :vaultId")
    suspend fun statesForVault(vaultId: String): List<LocalSyncState>

    @Query("SELECT * FROM local_sync_state WHERE fileId = :fileId")
    suspend fun stateFor(fileId: String): LocalSyncState?

    @Query("SELECT * FROM local_sync_state WHERE vaultId = :vaultId AND path = :path LIMIT 1")
    suspend fun stateForPath(vaultId: String, path: String): LocalSyncState?

    @Upsert
    suspend fun upsertState(state: LocalSyncState)

    @Query("DELETE FROM local_sync_state WHERE fileId = :fileId")
    suspend fun deleteState(fileId: String)

    @Query("SELECT * FROM pending_transfers WHERE vaultId = :vaultId ORDER BY createdAt ASC")
    suspend fun transfersFor(vaultId: String): List<PendingTransfer>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTransfer(transfer: PendingTransfer): Long

    @Query("DELETE FROM pending_transfers WHERE id = :id")
    suspend fun deleteTransfer(id: Long)

    @Query("DELETE FROM pending_transfers WHERE vaultId = :vaultId AND fileId = :fileId")
    suspend fun deleteTransfersForFile(vaultId: String, fileId: String)

    @Query("UPDATE pending_transfers SET attempts = attempts + 1 WHERE id = :id")
    suspend fun bumpTransferAttempts(id: Long)

    @Query("SELECT * FROM vault_cursors WHERE vaultId = :vaultId")
    suspend fun cursorFor(vaultId: String): VaultCursor?

    @Upsert
    suspend fun upsertCursor(cursor: VaultCursor)

    @Query("SELECT * FROM vault_cursors")
    suspend fun allCursors(): List<VaultCursor>
}

@Database(
    entities = [LocalSyncState::class, PendingTransfer::class, VaultCursor::class],
    version = 2,
    exportSchema = false
)
abstract class SyncDatabase : RoomDatabase() {
    abstract fun syncDao(): SyncDao
}
