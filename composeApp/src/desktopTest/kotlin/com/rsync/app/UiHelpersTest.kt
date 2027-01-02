package com.rsync.app

import com.rsync.app.ui.components.Tone
import com.rsync.app.ui.components.formatBytes
import com.rsync.app.ui.screens.auth.canSubmitAuth
import com.rsync.app.ui.screens.auth.nextThemeMode
import com.rsync.app.ui.screens.auth.turnstileReady
import com.rsync.app.ui.theme.ThemeMode
import com.rsync.app.ui.screens.sync.FileSortOrder
import com.rsync.app.ui.screens.sync.FileStatusFilter
import com.rsync.app.ui.screens.sync.filterAndSortSyncFiles
import com.rsync.app.ui.screens.sync.filterSyncFiles
import com.rsync.app.ui.screens.sync.sortSyncFiles
import com.rsync.app.ui.screens.sync.statusTone
import com.rsync.app.ui.screens.sync.suggestedRestorePath
import com.rsync.app.ui.screens.vaults.VaultSortOrder
import com.rsync.app.ui.screens.vaults.VaultStatusFilter
import com.rsync.app.ui.screens.vaults.filterAndSortVaults
import com.rsync.shared.app.AppState
import com.rsync.shared.app.ServerConfigStatus
import com.rsync.shared.app.SyncFileEntry
import com.rsync.shared.protocol.VaultDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UiHelpersTest {

    @Test
    fun localizationMapsHaveIdenticalKeys() {
        val zh = L10n.zhKeys()
        val en = L10n.enKeys()
        assertEquals(zh, en, "zh and en localization keys must stay 100% aligned")
        assertTrue(zh.isNotEmpty())
        assertTrue(L10n.hasKey("theme_mode"))
        assertTrue(L10n.hasKey("dynamic_color_title"))
        assertTrue(L10n.hasKey("files_search_hint"))
        assertTrue(L10n.hasKey("close"))
        assertTrue(L10n.hasKey("file_details_title"))
        assertTrue(L10n.hasKey("copy_logs"))
        assertTrue(L10n.hasKey("spaces_search_hint"))
        assertTrue(L10n.hasKey("reset_filter"))
    }

    @Test
    fun localizationFormatsPlaceholders() {
        assertEquals("删除于 3 分钟前 · 1.5 KB", L10n.tr("zh", "trash_deleted_at", "3 分钟前", "1.5 KB"))
        assertEquals("Deleted 3m ago · 1.5 KB", L10n.tr("en", "trash_deleted_at", "3m ago", "1.5 KB"))
        assertEquals("显示 2 / 5 个文件", L10n.tr("zh", "files_showing_count", 2, 5))
        assertEquals("Showing 2 of 5 files", L10n.tr("en", "files_showing_count", 2, 5))
        assertEquals("unknown_key_xyz", L10n.tr("en", "unknown_key_xyz"))
    }

    @Test
    fun formatBytesCoversAllUnitsAndNegativeClamp() {
        assertEquals("0 B", formatBytes(-100L))
        assertEquals("0 B", formatBytes(0L))
        assertEquals("512 B", formatBytes(512L))
        assertEquals("1.0 KB", formatBytes(1024L))
        assertEquals("1.5 KB", formatBytes(1536L))
        assertEquals("2.5 MB", formatBytes(2L * 1024 * 1024 + 512L * 1024))
        assertEquals("1.5 GB", formatBytes(1024L * 1024 * 1024 + 512L * 1024 * 1024))
    }

    @Test
    fun suggestedRestorePathPreservesDirAndExtension() {
        assertEquals("docs/notes (restored).txt", suggestedRestorePath("docs/notes.txt"))
        assertEquals("README (restored)", suggestedRestorePath("README"))
        assertEquals("a/b/archive.tar (restored).gz", suggestedRestorePath("a/b/archive.tar.gz"))
        assertEquals(".gitignore (restored)", suggestedRestorePath(".gitignore"))
    }

    @Test
    fun statusToneMapsEngineStates() {
        assertEquals(Tone.Neutral, statusTone(""))
        assertEquals(Tone.Neutral, statusTone("stopped"))
        assertEquals(Tone.Warn, statusTone("preparing"))
        assertEquals(Tone.Warn, statusTone("ws:connecting"))
        assertEquals(Tone.Danger, statusTone("upload_failed:timeout"))
        assertEquals(Tone.Danger, statusTone("conflict:notes.txt"))
        assertEquals(Tone.Danger, statusTone("root_missing"))
        assertEquals(Tone.Accent, statusTone("ws:synced"))
        assertEquals(Tone.Accent, statusTone("uploaded:notes.txt"))
    }

    @Test
    fun filterSyncFilesMatchesStatusAndCaseInsensitiveQuery() {
        val entries = listOf(
            SyncFileEntry(vaultId = "v1", fileId = "1", path = "docs/Report.pdf", revision = 2, sizeBytes = 100, deleted = false, updatedAt = 0L),
            SyncFileEntry(vaultId = "v1", fileId = "2", path = "notes/todo.md", revision = 1, sizeBytes = 50, deleted = true, updatedAt = 0L),
            SyncFileEntry(vaultId = "v1", fileId = "3", path = "docs/notes.txt", revision = 3, sizeBytes = 80, deleted = false, updatedAt = 0L)
        )
        assertEquals(3, filterSyncFiles(entries, "", FileStatusFilter.ALL).size)
        assertEquals(listOf("1", "3"), filterSyncFiles(entries, "", FileStatusFilter.SYNCED).map { it.fileId })
        assertEquals(listOf("2"), filterSyncFiles(entries, "", FileStatusFilter.DELETED).map { it.fileId })
        assertEquals(listOf("1"), filterSyncFiles(entries, "  report ", FileStatusFilter.ALL).map { it.fileId })
        assertEquals(listOf("3"), filterSyncFiles(entries, "NOTES", FileStatusFilter.SYNCED).map { it.fileId })
        assertTrue(filterSyncFiles(entries, "missing", FileStatusFilter.ALL).isEmpty())
    }

    @Test
    fun sortAndFilterSyncFilesSupportsAllOrdersAndTieBreakers() {
        val entries = listOf(
            SyncFileEntry(vaultId = "v1", fileId = "1", path = "docs/Zulu.txt", revision = 2, sizeBytes = 200, deleted = false, updatedAt = 1000L),
            SyncFileEntry(vaultId = "v1", fileId = "2", path = "docs/alpha.txt", revision = 5, sizeBytes = 200, deleted = false, updatedAt = 3000L),
            SyncFileEntry(vaultId = "v1", fileId = "3", path = "notes/mid.md", revision = 1, sizeBytes = 500, deleted = true, updatedAt = 2000L)
        )
        assertEquals(listOf("2", "1", "3"), sortSyncFiles(entries, FileSortOrder.NAME_ASC).map { it.fileId })
        assertEquals(listOf("2", "3", "1"), sortSyncFiles(entries, FileSortOrder.UPDATED_DESC).map { it.fileId })
        // Size tie (200 vs 200) breaks alphabetically by path: alpha.txt before Zulu.txt
        assertEquals(listOf("3", "2", "1"), sortSyncFiles(entries, FileSortOrder.SIZE_DESC).map { it.fileId })
        assertEquals(listOf("2", "1", "3"), sortSyncFiles(entries, FileSortOrder.REVISION_DESC).map { it.fileId })
        assertEquals(
            listOf("2", "1"),
            filterAndSortSyncFiles(entries, "docs/", FileStatusFilter.SYNCED, FileSortOrder.UPDATED_DESC).map { it.fileId }
        )
    }

    @Test
    fun filterAndSortVaultsHandlesStatusQueryAndSortOrders() {
        val vaults = listOf(
            VaultDto(id = "v1", name = "Work", usedBytes = 500, fileCount = 10),
            VaultDto(id = "v2", name = "archive", usedBytes = 2000, fileCount = 4),
            VaultDto(id = "v3", name = "Personal", usedBytes = 500, fileCount = 25)
        )
        val openIds = setOf("v1", "v3")

        assertEquals(
            listOf("v2", "v3", "v1"),
            filterAndSortVaults(vaults, openIds, "", VaultStatusFilter.ALL, VaultSortOrder.NAME_ASC).map { it.id }
        )
        assertEquals(
            listOf("v3", "v1"),
            filterAndSortVaults(vaults, openIds, "", VaultStatusFilter.OPEN, VaultSortOrder.FILES_DESC).map { it.id }
        )
        assertEquals(
            listOf("v2"),
            filterAndSortVaults(vaults, openIds, "", VaultStatusFilter.CLOSED, VaultSortOrder.USED_DESC).map { it.id }
        )
        // Equal usedBytes (500 vs 500) breaks alphabetically: Personal before Work
        assertEquals(
            listOf("v2", "v3", "v1"),
            filterAndSortVaults(vaults, openIds, "", VaultStatusFilter.ALL, VaultSortOrder.USED_DESC).map { it.id }
        )
        assertEquals(
            listOf("v3"),
            filterAndSortVaults(vaults, openIds, "  pers ", VaultStatusFilter.OPEN, VaultSortOrder.NAME_ASC).map { it.id }
        )
        assertTrue(filterAndSortVaults(vaults, openIds, "missing", VaultStatusFilter.ALL, VaultSortOrder.NAME_ASC).isEmpty())
    }

    @Test
    fun turnstileReadyRespectsServerConfigAndTokens() {
        val loading = AppState(serverConfigStatus = ServerConfigStatus.LOADING)
        assertFalse(turnstileReady(loading, null, ""))
        assertTrue(turnstileReady(loading, "widget-tok", ""))
        assertTrue(turnstileReady(loading, null, "manual-tok"))

        val noSiteKey = AppState(serverConfigStatus = ServerConfigStatus.LOADED, turnstileSiteKey = null)
        assertTrue(turnstileReady(noSiteKey, null, ""))

        val withSiteKey = AppState(serverConfigStatus = ServerConfigStatus.LOADED, turnstileSiteKey = "site-key")
        assertFalse(turnstileReady(withSiteKey, null, ""))
        assertTrue(turnstileReady(withSiteKey, "tok", ""))
    }

    @Test
    fun canSubmitAuthGuardsBusyInvalidUrlAndTurnstile() {
        assertTrue(canSubmitAuth(busy = false, hasUrlError = false, turnstileReady = true))
        assertFalse(canSubmitAuth(busy = true, hasUrlError = false, turnstileReady = true))
        assertFalse(canSubmitAuth(busy = false, hasUrlError = true, turnstileReady = true))
        assertFalse(canSubmitAuth(busy = false, hasUrlError = false, turnstileReady = false))
    }

    @Test
    fun nextThemeModeCyclesSystemLightDark() {
        assertEquals(ThemeMode.LIGHT, nextThemeMode(ThemeMode.SYSTEM))
        assertEquals(ThemeMode.DARK, nextThemeMode(ThemeMode.LIGHT))
        assertEquals(ThemeMode.SYSTEM, nextThemeMode(ThemeMode.DARK))
    }
}
