package com.rsync.app

import androidx.compose.runtime.Composable

/**
 * Platform back handling: on Android, intercepts the system back gesture /
 * button while [enabled]; on desktop there is no system back, so it is a
 * no-op. When disabled on Android the system default (exit) applies.
 */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)
