package com.rsync.shared.platform

import android.util.Log
import com.rsync.shared.AndroidPlatformContext
import com.rsync.shared.android.AndroidSyncPrefs
import com.rsync.shared.android.SyncForegroundService

private const val TAG = "BackgroundSyncHook"

actual fun onBackgroundSyncSettingsChanged(enabled: Boolean, bootStart: Boolean, paused: Boolean) {
    val context = AndroidPlatformContext.appContext
    if (context == null) {
        // initAndroidPlatform() has not run yet (MainActivity, the
        // service, and the boot receiver all call it first). There is
        // nowhere to mirror to; the controller re-invokes this hook
        // with the loaded settings after initialize.
        Log.w(TAG, "platform context not initialized; settings change dropped")
        return
    }
    // Mirror first, then reconcile the service: the service re-reads
    // the mirror in onStartCommand and stops itself if it says
    // "disabled", so the mirror must already hold the new values.
    AndroidSyncPrefs.write(
        context,
        AndroidSyncPrefs.Settings(
            backgroundSyncEnabled = enabled,
            bootStartEnabled = bootStart,
            syncPaused = paused
        )
    )
    reconcileService(enabled, paused)
}

actual fun refreshBackgroundSyncService() {
    val context = AndroidPlatformContext.appContext
    if (context == null) {
        Log.w(TAG, "platform context not initialized; refresh dropped")
        return
    }
    val settings = AndroidSyncPrefs.read(context)
    reconcileService(settings.backgroundSyncEnabled, settings.syncPaused)
}

/**
 * - enabled and not paused: (re)start the foreground service. Starting
 *   an already-running service just re-delivers onStartCommand, which
 *   re-runs ensureBackgroundSync — harmless and self-healing.
 * - disabled: stop the service.
 * - enabled but paused: leave the service as-is. If it is running, its
 *   notification shows "paused" and offers resume; if it is not, do
 *   not start it just to sit paused — a paused dataSync service still
 *   burns the Android 15+ 6-hour daily budget (see
 *   [SyncForegroundService]). Resuming re-enters here with
 *   paused=false and starts it.
 */
private fun reconcileService(enabled: Boolean, paused: Boolean) {
    val context = AndroidPlatformContext.appContext ?: return
    when {
        !enabled -> SyncForegroundService.stop(context)
        !paused -> SyncForegroundService.start(context)
        else -> Unit
    }
}
