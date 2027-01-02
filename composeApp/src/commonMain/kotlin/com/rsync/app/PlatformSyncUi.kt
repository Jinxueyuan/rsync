package com.rsync.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ClipEntry
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController

/**
 * Android SAF folder picker button: launches OpenDocumentTree, takes a
 * persistable read/write URI permission, and reports the tree URI via
 * [onPicked] (the caller binds it with
 * [RsyncController.setSafFolder]). Renders nothing on desktop, which
 * syncs a plain folder path instead.
 */
@Composable
expect fun SafFolderPickerButton(enabled: Boolean, onPicked: (String) -> Unit)

/**
 * Android background-sync settings section: foreground-service opt-in,
 * start-after-boot, notification-permission request, battery-
 * optimization guidance, pause/resume and sync-now. Renders nothing on
 * desktop (sync runs while the app is open there).
 */
@Composable
expect fun AndroidBackgroundSyncSection(controller: RsyncController, state: AppState)

/**
 * Builds a platform [ClipEntry] for plain text; when [sensitive] is true,
 * marks the clipboard entry as sensitive on platforms that support it
 * (e.g. Android 13+ hides the text in the system clipboard overlay).
 */
expect fun plainTextClipEntry(label: String, text: String, sensitive: Boolean = false): ClipEntry
