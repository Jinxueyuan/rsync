package com.rsync.app

import androidx.compose.ui.input.key.Key
import com.rsync.shared.app.MainTab

/** High-level actions triggered by desktop/hardware keyboard shortcuts inside the main shell. */
internal sealed interface KeyboardShortcutAction {
    data class SelectTab(val tab: MainTab) : KeyboardShortcutAction
    data object SyncNow : KeyboardShortcutAction
    data object TogglePause : KeyboardShortcutAction
}

/**
 * Resolves a key press with modifier flags into a [KeyboardShortcutAction], or `null` if the
 * key combination is not a registered app shortcut.
 *
 * Supported shortcuts (Ctrl on Windows/Linux, Cmd/Meta on macOS):
 * - Ctrl/Cmd + 1..4: switch between Sync, Spaces, Devices, Settings tabs
 * - Ctrl/Cmd + R: trigger immediate sync
 * - Ctrl/Cmd + Shift + P: pause or resume sync
 */
internal fun resolveKeyboardShortcut(
    key: Key,
    ctrlOrMeta: Boolean,
    shift: Boolean,
    alt: Boolean
): KeyboardShortcutAction? {
    if (!ctrlOrMeta || alt) return null
    return when {
        !shift && key == Key.One -> KeyboardShortcutAction.SelectTab(MainTab.SYNC)
        !shift && key == Key.Two -> KeyboardShortcutAction.SelectTab(MainTab.SPACES)
        !shift && key == Key.Three -> KeyboardShortcutAction.SelectTab(MainTab.DEVICES)
        !shift && key == Key.Four -> KeyboardShortcutAction.SelectTab(MainTab.SETTINGS)
        !shift && key == Key.R -> KeyboardShortcutAction.SyncNow
        shift && key == Key.P -> KeyboardShortcutAction.TogglePause
        else -> null
    }
}
