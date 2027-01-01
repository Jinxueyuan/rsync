package com.rsync.shared.android

import android.content.Context
import android.content.SharedPreferences

/**
 * Mirror of the background-sync settings in plain SharedPreferences.
 *
 * Written only by the platform hook
 * ([com.rsync.shared.platform.onBackgroundSyncSettingsChanged]) whenever
 * the controller's settings change; read by [BootReceiver] and
 * [SyncForegroundService], which can run in a fresh process where no
 * controller state exists yet. These are non-secret booleans, so they
 * deliberately live outside the Keystore-backed secure store: the boot
 * receiver must be able to read them without unlocking anything.
 */
object AndroidSyncPrefs {
    const val FILE_NAME = "android_sync"
    const val KEY_BACKGROUND_SYNC_ENABLED = "background_sync_enabled"
    const val KEY_BOOT_START_ENABLED = "boot_start_enabled"
    const val KEY_SYNC_PAUSED = "sync_paused"

    data class Settings(
        val backgroundSyncEnabled: Boolean = false,
        val bootStartEnabled: Boolean = false,
        val syncPaused: Boolean = false
    )

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun read(context: Context): Settings {
        val prefs = prefs(context)
        return Settings(
            backgroundSyncEnabled = prefs.getBoolean(KEY_BACKGROUND_SYNC_ENABLED, false),
            bootStartEnabled = prefs.getBoolean(KEY_BOOT_START_ENABLED, false),
            syncPaused = prefs.getBoolean(KEY_SYNC_PAUSED, false)
        )
    }

    fun write(context: Context, settings: Settings) {
        // commit(), not apply(): if the process dies right after the user
        // toggles a setting, the mirror the boot receiver reads after the
        // next reboot must already hold the new value.
        prefs(context).edit()
            .putBoolean(KEY_BACKGROUND_SYNC_ENABLED, settings.backgroundSyncEnabled)
            .putBoolean(KEY_BOOT_START_ENABLED, settings.bootStartEnabled)
            .putBoolean(KEY_SYNC_PAUSED, settings.syncPaused)
            .commit()
    }
}
