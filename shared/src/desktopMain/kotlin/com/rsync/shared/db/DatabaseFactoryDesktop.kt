package com.rsync.shared.db

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

actual fun openSyncDatabase(path: String): SyncDatabase {
    val file = File(path)
    val parent = file.parentFile
    if (parent != null) {
        parent.mkdirs()
        restrictPosixPermissionsBestEffort(parent, "rwx------")
    }
    if (!file.exists()) {
        runCatching { file.createNewFile() }
    }
    restrictPosixPermissionsBestEffort(file, "rw-------")
    restrictPosixPermissionsBestEffort(File("${file.absolutePath}-wal"), "rw-------")
    restrictPosixPermissionsBestEffort(File("${file.absolutePath}-shm"), "rw-------")
    return Room.databaseBuilder<SyncDatabase>(name = file.absolutePath)
        .setDriver(BundledSQLiteDriver())
        .addMigrations(MIGRATION_2_3)
        .fallbackToDestructiveMigration(dropAllTables = true)
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
}

private fun restrictPosixPermissionsBestEffort(target: File, permissions: String) {
    if (!target.exists()) return
    try {
        Files.setPosixFilePermissions(
            target.toPath(),
            PosixFilePermissions.fromString(permissions)
        )
    } catch (_: UnsupportedOperationException) {
        // Non-POSIX filesystem (e.g. Windows): ACLs apply instead.
    } catch (_: IOException) {
        // Best effort only.
    }
}
