package com.rsync.app

import androidx.compose.runtime.Composable
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController

@Composable
actual fun SafFolderPickerButton(enabled: Boolean, onPicked: (String) -> Unit) {
    // Desktop syncs a plain folder path; there is no SAF to pick from.
}

@Composable
actual fun AndroidBackgroundSyncSection(controller: RsyncController, state: AppState) {
    // Desktop has no foreground service; sync runs while the app is open.
}
