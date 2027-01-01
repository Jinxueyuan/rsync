package com.rsync.shared.platform

/**
 * Platform hook for the background-sync settings, called by the
 * controller whenever the user changes them (and once with the loaded
 * values after initialize, so the platform mirror below is never stale).
 *
 * Android actual: mirrors the values into the `android_sync`
 * SharedPreferences (keys `background_sync_enabled`,
 * `boot_start_enabled`, `sync_paused`) — the boot receiver and the
 * foreground service read that mirror because they can run in a fresh
 * process before any controller state exists — and starts/stops the
 * foreground service to match.
 *
 * Desktop actual: no-op (desktop sync runs while the app is open).
 */
expect fun onBackgroundSyncSettingsChanged(enabled: Boolean, bootStart: Boolean, paused: Boolean)

/**
 * Reconciles the platform background-sync machinery with the mirrored
 * settings without changing them. Android: starts the foreground
 * service when background sync is enabled and not paused, stops it when
 * disabled, and leaves a paused-but-enabled service running so its
 * notification can offer "resume". Desktop: no-op.
 */
expect fun refreshBackgroundSyncService()
