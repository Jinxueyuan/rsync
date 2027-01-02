package com.rsync.shared

import com.rsync.shared.sync.SyncPathFilter
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncPathFilterTest {

    @Test
    fun ignoresInternalRootDirsOnlyAtRoot() {
        assertTrue(SyncPathFilter.isIgnoredSegment(".sync-tmp", isRootSegment = true))
        assertTrue(SyncPathFilter.isIgnoredSegment(".rsync-state", isRootSegment = true))
        assertTrue(SyncPathFilter.isIgnoredRelativePath(".sync-tmp/part-1"))
        assertTrue(SyncPathFilter.isIgnoredRelativePath(".rsync-state/vault-1.sentinel"))
        assertTrue(SyncPathFilter.isIgnoredRelativePath(".sync-tmp"))

        assertFalse(SyncPathFilter.isIgnoredSegment(".sync-tmp", isRootSegment = false))
        assertFalse(SyncPathFilter.isIgnoredSegment(".rsync-state", isRootSegment = false))
        assertFalse(SyncPathFilter.isIgnoredRelativePath("nested/.sync-tmp/file.txt"))
    }

    @Test
    fun ignoresAndroidMediaStoreTrashedAndPendingFiles() {
        assertTrue(
            SyncPathFilter.isIgnoredSegment(
                ".trashed-1767225600-video.mp4",
                isRootSegment = true
            )
        )
        assertTrue(
            SyncPathFilter.isIgnoredRelativePath(
                ".trashed-1767225600-video.mp4"
            )
        )
        assertTrue(
            SyncPathFilter.isIgnoredRelativePath(
                "DCIM/Camera/.trashed-1767225600-IMG_0001.jpg"
            )
        )
        assertTrue(
            SyncPathFilter.isIgnoredRelativePath(
                "Downloads/.pending-1767225600-archive.zip"
            )
        )
    }

    @Test
    fun ignoresDesktopOsTrashDirectories() {
        assertTrue(SyncPathFilter.isIgnoredRelativePath(".Trash-1000/files/doc.pdf"))
        assertTrue(SyncPathFilter.isIgnoredRelativePath("sub/.Trash-1000/info/a.trashinfo"))
        assertTrue(SyncPathFilter.isIgnoredRelativePath("\$RECYCLE.BIN/S-1-5-21/file.bin"))
        assertTrue(SyncPathFilter.isIgnoredRelativePath("\$recycle.bin\\S-1-5-21\\file.bin"))
        assertTrue(SyncPathFilter.isIgnoredRelativePath(".Trash/file.bin"))
        assertTrue(SyncPathFilter.isIgnoredRelativePath(".Trashes/501/file.bin"))
    }

    @Test
    fun allowsNormalFilesAndUserDotfiles() {
        assertFalse(SyncPathFilter.isIgnoredRelativePath("video.mp4"))
        assertFalse(SyncPathFilter.isIgnoredRelativePath("docs/notes.md"))
        assertFalse(SyncPathFilter.isIgnoredRelativePath(".gitignore"))
        assertFalse(SyncPathFilter.isIgnoredRelativePath(".env"))
        assertFalse(SyncPathFilter.isIgnoredRelativePath(".obsidian/workspace.json"))
        assertFalse(SyncPathFilter.isIgnoredRelativePath("trashed-report.txt"))
        assertFalse(SyncPathFilter.isIgnoredRelativePath("pending-review.docx"))
    }
}
