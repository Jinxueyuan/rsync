package com.rsync.shared.db

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.rsync.shared.AndroidPlatformContext
import kotlinx.coroutines.Dispatchers
import java.io.File

actual fun openSyncDatabase(path: String): SyncDatabase {
    val file = File(path)
    file.parentFile?.mkdirs()
    val context = AndroidPlatformContext.appContext
        ?: error("initAndroidPlatform(context) must be called before opening the database")
    return Room.databaseBuilder<SyncDatabase>(context, SyncDatabase::class.java, file.absolutePath)
        .setDriver(BundledSQLiteDriver())
        .addMigrations(MIGRATION_2_3)
        .fallbackToDestructiveMigration(dropAllTables = true)
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
}
