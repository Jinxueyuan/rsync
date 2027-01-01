package com.rsync.shared.sync

import java.io.File

/**
 * Desktop has no Storage Access Framework: the engine runs directly
 * against the user's folder, so there is no mirror to bridge.
 */
actual fun createSafBridge(
    vaultId: String,
    treeUri: String,
    mirrorDir: File,
    onEvent: (String) -> Unit
): SafBridge? = null
