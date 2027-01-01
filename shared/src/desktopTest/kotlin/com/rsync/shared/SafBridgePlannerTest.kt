package com.rsync.shared

import com.rsync.shared.sync.BridgeAction
import com.rsync.shared.sync.BridgeEntry
import com.rsync.shared.sync.BridgeStateEntry
import com.rsync.shared.sync.bridgeMassDeleteSuspected
import com.rsync.shared.sync.planBridgeSync
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Planner semantics for the SAF <-> mirror bridge. The planner is pure
 * (no I/O), so every case is just three maps in, actions out.
 */
class SafBridgePlannerTest {

    private fun file(path: String, hash: String?, size: Long = 10, ms: Long = 100) =
        BridgeEntry(path, isDirectory = false, size = size, modifiedMs = ms, hash = hash)

    private fun dir(path: String) =
        BridgeEntry(path, isDirectory = true, size = 0, modifiedMs = 0, hash = null)

    private fun state(
        hash: String,
        safSize: Long = 10, safMs: Long = 100,
        mirrorSize: Long = 10, mirrorMs: Long = 100
    ) = BridgeStateEntry(hash, safSize, safMs, mirrorSize, mirrorMs)

    private fun dirState() = BridgeStateEntry("", 0, 0, 0, 0)

    @Test
    fun unchangedBothSidesNoActions() {
        val actions = planBridgeSync(
            saf = mapOf("a.txt" to file("a.txt", "h1")),
            mirror = mapOf("a.txt" to file("a.txt", "h1")),
            state = mapOf("a.txt" to state("h1"))
        )
        assertEquals(emptyList(), actions)
    }

    @Test
    fun onlySafChangedCopiesToMirror() {
        val actions = planBridgeSync(
            saf = mapOf("a.txt" to file("a.txt", "h2", size = 12, ms = 200)),
            mirror = mapOf("a.txt" to file("a.txt", "h1")),
            state = mapOf("a.txt" to state("h1"))
        )
        assertEquals(listOf(BridgeAction.CopySafToMirror("a.txt")), actions)
    }

    @Test
    fun onlyMirrorChangedCopiesToSaf() {
        val actions = planBridgeSync(
            saf = mapOf("a.txt" to file("a.txt", "h1")),
            mirror = mapOf("a.txt" to file("a.txt", "h2", size = 12, ms = 200)),
            state = mapOf("a.txt" to state("h1"))
        )
        assertEquals(listOf(BridgeAction.CopyMirrorToSaf("a.txt")), actions)
    }

    @Test
    fun bothChangedDifferentHashConflicts() {
        val actions = planBridgeSync(
            saf = mapOf("a.txt" to file("a.txt", "h2", ms = 200)),
            mirror = mapOf("a.txt" to file("a.txt", "h3", ms = 300)),
            state = mapOf("a.txt" to state("h1"))
        )
        assertEquals(
            listOf(BridgeAction.ConflictKeepMirrorSaveSafCopy("a.txt")), actions
        )
    }

    @Test
    fun bothChangedSameHashAdopts() {
        val actions = planBridgeSync(
            saf = mapOf("a.txt" to file("a.txt", "h2", ms = 200)),
            mirror = mapOf("a.txt" to file("a.txt", "h2", ms = 300)),
            state = mapOf("a.txt" to state("h1"))
        )
        assertEquals(listOf(BridgeAction.AdoptState("a.txt", "h2")), actions)
    }

    @Test
    fun safDeletedMirrorUnchangedDeletesMirror() {
        val actions = planBridgeSync(
            saf = emptyMap(),
            mirror = mapOf("a.txt" to file("a.txt", "h1")),
            state = mapOf("a.txt" to state("h1"))
        )
        assertEquals(listOf(BridgeAction.DeleteMirror("a.txt")), actions)
    }

    @Test
    fun mirrorDeletedSafUnchangedDeletesSaf() {
        val actions = planBridgeSync(
            saf = mapOf("a.txt" to file("a.txt", "h1")),
            mirror = emptyMap(),
            state = mapOf("a.txt" to state("h1"))
        )
        assertEquals(listOf(BridgeAction.DeleteSaf("a.txt")), actions)
    }

    @Test
    fun deleteVsModifyModifyWinsBothDirections() {
        // SAF deleted, mirror modified -> restore into SAF.
        assertEquals(
            listOf(BridgeAction.CopyMirrorToSaf("a.txt")),
            planBridgeSync(
                saf = emptyMap(),
                mirror = mapOf("a.txt" to file("a.txt", "h2", ms = 200)),
                state = mapOf("a.txt" to state("h1"))
            )
        )
        // Mirror deleted, SAF modified -> restore into mirror.
        assertEquals(
            listOf(BridgeAction.CopySafToMirror("a.txt")),
            planBridgeSync(
                saf = mapOf("a.txt" to file("a.txt", "h2", ms = 200)),
                mirror = emptyMap(),
                state = mapOf("a.txt" to state("h1"))
            )
        )
    }

    @Test
    fun newFileSingleSideCopiesToOther() {
        assertEquals(
            listOf(BridgeAction.CopySafToMirror("new.txt")),
            planBridgeSync(
                saf = mapOf("new.txt" to file("new.txt", "h1")),
                mirror = emptyMap(),
                state = emptyMap()
            )
        )
        assertEquals(
            listOf(BridgeAction.CopyMirrorToSaf("new.txt")),
            planBridgeSync(
                saf = emptyMap(),
                mirror = mapOf("new.txt" to file("new.txt", "h1")),
                state = emptyMap()
            )
        )
    }

    @Test
    fun newFileBothSidesSameHashAdoptsDifferentConflicts() {
        assertEquals(
            listOf(BridgeAction.AdoptState("a.txt", "h1")),
            planBridgeSync(
                saf = mapOf("a.txt" to file("a.txt", "h1")),
                mirror = mapOf("a.txt" to file("a.txt", "h1", ms = 200)),
                state = emptyMap()
            )
        )
        assertEquals(
            listOf(BridgeAction.ConflictKeepMirrorSaveSafCopy("a.txt")),
            planBridgeSync(
                saf = mapOf("a.txt" to file("a.txt", "h1")),
                mirror = mapOf("a.txt" to file("a.txt", "h2")),
                state = emptyMap()
            )
        )
    }

    @Test
    fun goneFromBothSidesForgetsState() {
        assertEquals(
            listOf(BridgeAction.ForgetState("a.txt")),
            planBridgeSync(
                saf = emptyMap(),
                mirror = emptyMap(),
                state = mapOf("a.txt" to state("h1"))
            )
        )
    }

    @Test
    fun nullHashUsesSizeAndMtimeAgainstState() {
        // Size changed, no hash -> changed.
        assertEquals(
            listOf(BridgeAction.CopySafToMirror("a.txt")),
            planBridgeSync(
                saf = mapOf("a.txt" to file("a.txt", null, size = 99)),
                mirror = mapOf("a.txt" to file("a.txt", null)),
                state = mapOf("a.txt" to state("h1"))
            )
        )
        // Same size, mtime moved -> changed.
        assertEquals(
            listOf(BridgeAction.CopyMirrorToSaf("a.txt")),
            planBridgeSync(
                saf = mapOf("a.txt" to file("a.txt", null)),
                mirror = mapOf("a.txt" to file("a.txt", null, ms = 555)),
                state = mapOf("a.txt" to state("h1"))
            )
        )
        // Same size, unknown mtime (0) -> assumed unchanged, but the
        // drifted metadata is adopted so it is recorded.
        assertEquals(
            listOf(BridgeAction.AdoptState("a.txt", "h1")),
            planBridgeSync(
                saf = mapOf("a.txt" to file("a.txt", null, ms = 0)),
                mirror = mapOf("a.txt" to file("a.txt", null)),
                state = mapOf("a.txt" to state("h1"))
            )
        )
    }

    @Test
    fun metadataDriftWithSameHashAdopts() {
        // Content identical to baseline but SAF mtime was touched.
        assertEquals(
            listOf(BridgeAction.AdoptState("a.txt", "h1")),
            planBridgeSync(
                saf = mapOf("a.txt" to file("a.txt", "h1", ms = 999)),
                mirror = mapOf("a.txt" to file("a.txt", "h1")),
                state = mapOf("a.txt" to state("h1"))
            )
        )
    }

    @Test
    fun newDirectoryCreatedOnOtherSide() {
        assertEquals(
            listOf(BridgeAction.MkdirMirror("docs")),
            planBridgeSync(
                saf = mapOf("docs" to dir("docs")),
                mirror = emptyMap(),
                state = emptyMap()
            )
        )
        assertEquals(
            listOf(BridgeAction.MkdirSaf("docs")),
            planBridgeSync(
                saf = emptyMap(),
                mirror = mapOf("docs" to dir("docs")),
                state = emptyMap()
            )
        )
    }

    @Test
    fun knownDirectoryDeletedOneSideRemovedWhenEmpty() {
        assertEquals(
            listOf(BridgeAction.RemoveDirSaf("docs")),
            planBridgeSync(
                saf = mapOf("docs" to dir("docs")),
                mirror = emptyMap(),
                state = mapOf("docs" to dirState())
            )
        )
        assertEquals(
            listOf(BridgeAction.RemoveDirMirror("docs")),
            planBridgeSync(
                saf = emptyMap(),
                mirror = mapOf("docs" to dir("docs")),
                state = mapOf("docs" to dirState())
            )
        )
    }

    @Test
    fun directoryWithChildrenIsKeptWhileFilesReconcile() {
        // Mirror deleted the whole tree; SAF files are unchanged, so
        // they get deleted, but the directory itself is only removed
        // on a later round once it is actually empty.
        val actions = planBridgeSync(
            saf = mapOf(
                "docs" to dir("docs"),
                "docs/a.txt" to file("docs/a.txt", "h1")
            ),
            mirror = emptyMap(),
            state = mapOf(
                "docs" to dirState(),
                "docs/a.txt" to state("h1")
            )
        )
        assertEquals(listOf(BridgeAction.DeleteSaf("docs/a.txt")), actions)
    }

    @Test
    fun directoryBothSidesAdoptsMarkerOnce() {
        assertEquals(
            listOf(BridgeAction.AdoptState("docs", "")),
            planBridgeSync(
                saf = mapOf("docs" to dir("docs")),
                mirror = mapOf("docs" to dir("docs")),
                state = emptyMap()
            )
        )
        assertEquals(
            emptyList(),
            planBridgeSync(
                saf = mapOf("docs" to dir("docs")),
                mirror = mapOf("docs" to dir("docs")),
                state = mapOf("docs" to dirState())
            )
        )
    }

    @Test
    fun emptyDirectoryYieldsToFileAtSamePath() {
        // SAF replaced the file with an empty directory; mirror file
        // unchanged -> directory removed, file restored into SAF, and
        // the removal is ordered before the copy.
        val actions = planBridgeSync(
            saf = mapOf("a.txt" to dir("a.txt")),
            mirror = mapOf("a.txt" to file("a.txt", "h1")),
            state = mapOf("a.txt" to state("h1"))
        )
        assertEquals(
            listOf(
                BridgeAction.RemoveDirSaf("a.txt"),
                BridgeAction.CopyMirrorToSaf("a.txt")
            ),
            actions
        )
    }

    @Test
    fun actionOrderingMkdirBeforeCopyDeleteBeforeRemoveDir() {
        val actions = planBridgeSync(
            saf = mapOf(
                "docs" to dir("docs"),
                "docs/new.txt" to file("docs/new.txt", "h9"),
                "old" to dir("old")
            ),
            mirror = mapOf(
                "gone.txt" to file("gone.txt", "h1")
            ),
            state = mapOf(
                "gone.txt" to state("h1"),
                "old" to dirState()
            )
        )
        assertEquals(
            listOf(
                BridgeAction.MkdirMirror("docs"),
                BridgeAction.CopySafToMirror("docs/new.txt"),
                BridgeAction.DeleteMirror("gone.txt"),
                BridgeAction.RemoveDirSaf("old")
            ),
            actions
        )
    }

    @Test
    fun massDeleteGuardTripsOnCollapse() {
        // One side empty.
        assertTrue(bridgeMassDeleteSuspected(stateCount = 50, safCount = 0, mirrorCount = 50))
        assertTrue(bridgeMassDeleteSuspected(stateCount = 50, safCount = 50, mirrorCount = 0))
        // More than 80% gone.
        assertTrue(bridgeMassDeleteSuspected(stateCount = 50, safCount = 9, mirrorCount = 50))
        assertTrue(bridgeMassDeleteSuspected(stateCount = 10, safCount = 50, mirrorCount = 1))
    }

    @Test
    fun massDeleteGuardAllowsNormalShrinkage() {
        // Exactly 80% gone is not "more than 80%".
        assertFalse(bridgeMassDeleteSuspected(stateCount = 50, safCount = 10, mirrorCount = 50))
        // Ordinary deletions.
        assertFalse(bridgeMassDeleteSuspected(stateCount = 50, safCount = 40, mirrorCount = 45))
        // Small trees are exempt (deleting everything is plausible).
        assertFalse(bridgeMassDeleteSuspected(stateCount = 9, safCount = 0, mirrorCount = 0))
        // First sync: no baseline yet.
        assertFalse(bridgeMassDeleteSuspected(stateCount = 0, safCount = 0, mirrorCount = 30))
    }
}
