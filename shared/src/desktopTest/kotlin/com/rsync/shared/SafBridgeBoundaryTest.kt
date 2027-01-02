package com.rsync.shared

import com.rsync.shared.sync.BridgeAction
import com.rsync.shared.sync.BridgeEntry
import com.rsync.shared.sync.BridgeStateEntry
import com.rsync.shared.sync.bridgeMassDeleteSuspected
import com.rsync.shared.sync.buildSafConflictPath
import com.rsync.shared.sync.parseSafTempTargetName
import com.rsync.shared.sync.planBridgeSync
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafBridgeBoundaryTest {
    private val tempPrefix = ".rsync-saf-tmp-"

    @Test
    fun buildSafConflictPathHandlesExtensionsDotfilesAndCollisions() {
        val stamp = "20270102-120000"

        assertEquals(
            "docs/report.conflict-$stamp.pdf",
            buildSafConflictPath("docs/report.pdf", stamp) { false }
        )
        assertEquals(
            "archive.tar.conflict-$stamp.gz",
            buildSafConflictPath("archive.tar.gz", stamp) { false }
        )
        assertEquals(
            "README.conflict-$stamp",
            buildSafConflictPath("README", stamp) { false }
        )
        assertEquals(
            "sub/.gitignore.conflict-$stamp",
            buildSafConflictPath("sub/.gitignore", stamp) { false }
        )

        val taken = setOf(
            "notes.conflict-$stamp.txt",
            "notes.conflict-$stamp-2.txt"
        )
        assertEquals(
            "notes.conflict-$stamp-3.txt",
            buildSafConflictPath("notes.txt", stamp) { it in taken }
        )
    }

    @Test
    fun parseSafTempTargetNameExtractsValidAndRejectsMalformedNames() {
        val uuid = "12345678-1234-1234-1234-1234567890ab"
        val valid = "$tempPrefix$uuid-photo.jpg"
        assertEquals(
            "photo.jpg",
            parseSafTempTargetName(valid, tempPrefix) { it }
        )

        assertNull(parseSafTempTargetName("regular.txt", tempPrefix) { it })
        assertNull(parseSafTempTargetName("${tempPrefix}short-photo.jpg", tempPrefix) { it })
        assertNull(parseSafTempTargetName("$tempPrefix$uuid-", tempPrefix) { it })
        assertNull(parseSafTempTargetName("${tempPrefix}${uuid}_photo.jpg", tempPrefix) { it })
        assertNull(
            parseSafTempTargetName("$tempPrefix$uuid-..", tempPrefix) { seg ->
                if (seg == "..") null else seg
            }
        )
    }

    @Test
    fun planBridgeSyncForgetsStateWhenBothSidesDeleted() {
        val state = mapOf(
            "gone.txt" to BridgeStateEntry("h1", 10, 1000, 10, 1000)
        )
        val actions = planBridgeSync(emptyMap(), emptyMap(), state)
        assertEquals(listOf(BridgeAction.ForgetState("gone.txt")), actions)
    }

    @Test
    fun planBridgeSyncCreatesAndRemovesEmptyDirectoriesSymmetrically() {
        val safOnlyDir = mapOf("newdir" to BridgeEntry("newdir", isDirectory = true, size = 0, modifiedMs = 0, hash = null))
        assertEquals(
            listOf(BridgeAction.MkdirMirror("newdir")),
            planBridgeSync(safOnlyDir, emptyMap(), emptyMap())
        )

        val mirrorOnlyDir = mapOf("mdir" to BridgeEntry("mdir", isDirectory = true, size = 0, modifiedMs = 0, hash = null))
        assertEquals(
            listOf(BridgeAction.MkdirSaf("mdir")),
            planBridgeSync(emptyMap(), mirrorOnlyDir, emptyMap())
        )

        // Previously synced empty dir removed on SAF -> remove from mirror
        val dirState = mapOf("olddir" to BridgeStateEntry("", 0, 0, 0, 0))
        val mirrorStillHasDir = mapOf("olddir" to BridgeEntry("olddir", isDirectory = true, size = 0, modifiedMs = 0, hash = null))
        assertEquals(
            listOf(BridgeAction.RemoveDirMirror("olddir")),
            planBridgeSync(emptyMap(), mirrorStillHasDir, dirState)
        )
    }

    @Test
    fun planBridgeSyncResolvesFileVsDirectoryTypeConflictWithoutCrash() {
        val saf = mapOf("item" to BridgeEntry("item", isDirectory = false, size = 5, modifiedMs = 2000, hash = "h-file"))
        val mirror = mapOf("item" to BridgeEntry("item", isDirectory = true, size = 0, modifiedMs = 2000, hash = null))
        val actions = planBridgeSync(saf, mirror, emptyMap())
        assertTrue(actions.isNotEmpty())
        assertTrue(actions.first() is BridgeAction.DeleteSaf || actions.first() is BridgeAction.RemoveDirMirror)
    }

    @Test
    fun massDeleteGuardTripsOnlyAboveThreshold() {
        assertFalse(bridgeMassDeleteSuspected(stateCount = 5, safCount = 0, mirrorCount = 5))
        assertTrue(bridgeMassDeleteSuspected(stateCount = 30, safCount = 0, mirrorCount = 30))
        assertFalse(bridgeMassDeleteSuspected(stateCount = 30, safCount = 25, mirrorCount = 30))
    }
}
