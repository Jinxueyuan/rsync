package com.rsync.shared.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.rsync.shared.initAndroidPlatform

/**
 * Restarts background sync after a reboot when the user opted in.
 *
 * Reads only the [AndroidSyncPrefs] mirror: at boot time no controller
 * exists yet, and the mirror holds exactly the three booleans needed
 * for the decision. The receiver is not direct-boot aware, so
 * BOOT_COMPLETED arrives after the user first unlocks the device —
 * which is also when the credential-encrypted preferences and the
 * Keystore-backed vault keys become readable. Starting a foreground
 * service from BOOT_COMPLETED is exempt from the Android 12+
 * background-start restrictions.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        // Fresh process: make the platform context (secure store, file
        // dirs) available before the service creates the controller.
        initAndroidPlatform(context.applicationContext)
        val settings = AndroidSyncPrefs.read(context)
        if (settings.backgroundSyncEnabled && settings.bootStartEnabled && !settings.syncPaused) {
            Log.i(TAG, "boot completed; starting background sync service")
            SyncForegroundService.start(context)
        } else {
            Log.i(TAG, "boot completed; background sync not started (settings=$settings)")
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
