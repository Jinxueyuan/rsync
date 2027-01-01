package com.rsync.shared.app

/**
 * Process-wide singleton on Android: the UI, the background-sync
 * foreground service and the boot receiver must all drive the SAME
 * controller (one set of engines/bridges, one state flow), including
 * when the service starts the process before any Activity exists.
 * Activity recreation therefore reuses this instance and must not
 * close it (see App.kt); process death is the teardown, and persisted
 * state (tokens, stored keys, SAF bindings, toggles) is re-read by
 * initialize()/ensureBackgroundSync() in the next process.
 */
private val sharedController: RsyncController by lazy { RsyncAppController() }

actual fun createAppController(): RsyncController = sharedController
