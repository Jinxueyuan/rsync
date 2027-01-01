package com.rsync.shared.platform

// Desktop has no foreground-service equivalent: sync runs while the app
// process is alive, so the background-sync settings need no platform
// machinery here. The settings themselves are still persisted by the
// controller and shown in the UI; they only take effect on Android.

actual fun onBackgroundSyncSettingsChanged(enabled: Boolean, bootStart: Boolean, paused: Boolean) {
    // No-op on desktop.
}

actual fun refreshBackgroundSyncService() {
    // No-op on desktop.
}
