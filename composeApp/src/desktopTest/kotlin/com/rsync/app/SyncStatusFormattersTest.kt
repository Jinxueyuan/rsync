package com.rsync.app

import androidx.compose.ui.input.key.Key
import com.rsync.app.ui.components.formatRelativeTime
import com.rsync.app.ui.screens.sync.TrashSortOrder
import com.rsync.app.ui.screens.sync.filterAndSortTrashEntries
import com.rsync.app.ui.screens.sync.formatEventLabel
import com.rsync.app.ui.screens.sync.formatStatusLabel
import com.rsync.app.ui.screens.sync.suggestedRestorePath
import com.rsync.shared.app.MainTab
import com.rsync.shared.app.TrashEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncStatusFormattersTest {

    @Test
    fun formatStatusLabelMapsCoreAndParameterizedStates() {
        assertEquals("等待变更", formatStatusLabel("", "zh"))
        assertEquals("Waiting for changes", formatStatusLabel("   ", "en"))
        assertEquals("已停止", formatStatusLabel("stopped", "zh"))
        assertEquals("Paused", formatStatusLabel("paused", "en"))
        assertEquals("实时同步中", formatStatusLabel("ws:synced", "zh"))
        assertEquals("Connecting", formatStatusLabel("ws:connecting", "en"))
        assertEquals("ws:custom_state", formatStatusLabel("ws:custom_state", "en"))
        assertEquals("已上传 docs/a.txt", formatStatusLabel("uploaded:docs/a.txt", "zh"))
        assertEquals("Downloaded notes/b.md", formatStatusLabel("downloaded:notes/b.md", "en"))
        assertEquals("Conflict: a:b.txt", formatStatusLabel("conflict:a:b.txt", "en"))
        assertEquals("SAF folder synced (4 changes)", formatStatusLabel("saf_synced:4", "en"))
        assertEquals("Path collision: Foo.txt", formatStatusLabel("path_case_collision:Foo.txt", "en"))
    }

    @Test
    fun formatStatusLabelSanitizesTransportAndGenericFailures() {
        assertEquals(
            "Failed: Network timed out; will retry automatically",
            formatStatusLabel("upload_failed:Socket timeout has expired", "en")
        )
        assertEquals(
            "失败：网络连接超时，稍后自动重试",
            formatStatusLabel("pull_failed:network_timeout", "zh")
        )
        assertEquals(
            "Failed: Network connection failed; will retry automatically",
            formatStatusLabel("sync_failed:network_error", "en")
        )
        assertEquals(
            "Sync failed; will retry automatically",
            formatStatusLabel("upload_failed:raw internal detail", "en")
        )
        assertEquals("unrecognized_token", formatStatusLabel("unrecognized_token", "en"))
    }

    @Test
    fun formatEventLabelPreservesVaultPrefixAndDegradesMalformedLines() {
        assertEquals("[Work] Live sync", formatEventLabel("[Work] ws:synced", "en"))
        assertEquals("[个人笔记] 已上传 a/b.md", formatEventLabel("[个人笔记] uploaded:a/b.md", "zh"))
        assertEquals("Live sync", formatEventLabel("ws:synced", "en"))
        assertEquals("[unclosed-prefix", formatEventLabel("[unclosed-prefix", "en"))
    }

    @Test
    fun formatRelativeTimeCoversBoundariesAndFutureClamp() {
        val now = 1_700_000_000_000L
        assertEquals("—", formatRelativeTime(null, now, "en"))
        assertEquals("—", formatRelativeTime(0L, now, "zh"))
        assertEquals("—", formatRelativeTime(-5000L, now, "en"))
        // Future timestamp clamps to 0 delta -> just now
        assertEquals("just now", formatRelativeTime(now + 60_000L, now, "en"))
        assertEquals("刚刚", formatRelativeTime(now - 30_000L, now, "zh"))
        assertEquals("5 min ago", formatRelativeTime(now - 5 * 60_000L, now, "en"))
        assertEquals("3 小时前", formatRelativeTime(now - 3 * 3_600_000L, now, "zh"))
        assertEquals("2 d ago", formatRelativeTime(now - 2 * 86_400_000L, now, "en"))
    }

    @Test
    fun suggestedRestorePathHandlesEdgeCases() {
        assertEquals("report (restored).pdf", suggestedRestorePath("report.pdf"))
        assertEquals("dir/sub/.env (restored)", suggestedRestorePath("dir/sub/.env"))
        assertEquals("dir/noext (restored)", suggestedRestorePath("dir/noext"))
    }

    @Test
    fun filterAndSortTrashEntriesCoversOrdersNullPathAndQuery() {
        val items = listOf(
            TrashEntry("f1", "docs/Zebra.txt", "v1", 2, 100L, 1000L),
            TrashEntry("f2", "docs/alpha.txt", "v2", 1, 300L, 3000L),
            TrashEntry("f3", null, "v3", 1, 300L, 2000L)
        )
        assertEquals(listOf("f2", "f3", "f1"), filterAndSortTrashEntries(items, "", TrashSortOrder.DELETED_DESC).map { it.fileId })
        assertEquals(listOf("f2", "f1", "f3"), filterAndSortTrashEntries(items, "", TrashSortOrder.NAME_ASC).map { it.fileId })
        // Equal size (300 vs 300): "docs/alpha.txt" sorts before fallback fileId "f3"
        assertEquals(listOf("f2", "f3", "f1"), filterAndSortTrashEntries(items, "", TrashSortOrder.SIZE_DESC).map { it.fileId })
        // Null path entries are excluded when a non-blank search query is active
        assertEquals(listOf("f1"), filterAndSortTrashEntries(items, "  zebra ", TrashSortOrder.DELETED_DESC).map { it.fileId })
        assertTrue(filterAndSortTrashEntries(items, "missing", TrashSortOrder.DELETED_DESC).isEmpty())
    }

    @Test
    fun resolveKeyboardShortcutMapsExpectedModifiersAndIgnoresPlainKeys() {
        assertEquals(
            KeyboardShortcutAction.SelectTab(MainTab.SYNC),
            resolveKeyboardShortcut(Key.One, ctrlOrMeta = true, shift = false, alt = false)
        )
        assertEquals(
            KeyboardShortcutAction.SelectTab(MainTab.SPACES),
            resolveKeyboardShortcut(Key.Two, ctrlOrMeta = true, shift = false, alt = false)
        )
        assertEquals(
            KeyboardShortcutAction.SelectTab(MainTab.DEVICES),
            resolveKeyboardShortcut(Key.Three, ctrlOrMeta = true, shift = false, alt = false)
        )
        assertEquals(
            KeyboardShortcutAction.SelectTab(MainTab.SETTINGS),
            resolveKeyboardShortcut(Key.Four, ctrlOrMeta = true, shift = false, alt = false)
        )
        assertEquals(
            KeyboardShortcutAction.SyncNow,
            resolveKeyboardShortcut(Key.R, ctrlOrMeta = true, shift = false, alt = false)
        )
        assertEquals(
            KeyboardShortcutAction.TogglePause,
            resolveKeyboardShortcut(Key.P, ctrlOrMeta = true, shift = true, alt = false)
        )
        // Plain keys, Alt combos, or unmapped shift combos must not fire
        assertNull(resolveKeyboardShortcut(Key.One, ctrlOrMeta = false, shift = false, alt = false))
        assertNull(resolveKeyboardShortcut(Key.R, ctrlOrMeta = true, shift = false, alt = true))
        assertNull(resolveKeyboardShortcut(Key.P, ctrlOrMeta = true, shift = false, alt = false))
    }
}
