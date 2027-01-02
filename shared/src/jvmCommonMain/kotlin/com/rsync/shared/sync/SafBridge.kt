package com.rsync.shared.sync

import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * SAF mirror bridge contract.
 *
 * The sync engine keeps running against a private mirror directory
 * (plain [File]s, untouched by this layer). On Android the user picks a
 * real folder through the Storage Access Framework; this bridge keeps
 * that SAF tree and the engine's mirror directory in sync in both
 * directions, so edits made by other apps in the SAF tree reach the
 * engine (and thus other devices), and engine-applied remote changes
 * appear in the SAF tree.
 *
 * Implementations are created through [createSafBridge]; on platforms
 * without SAF (desktop) it returns null and the caller simply runs the
 * engine against the user folder directly, as before.
 */
interface SafBridge {
    /**
     * True while bridge work the user is waiting on is queued or
     * running: the initial pass, an explicit [syncNow] / observer-
     * triggered round (including its debounce), or a round that is
     * actually applying actions. A periodic safety-net round that
     * finds nothing to do does not flip this, so the notification
     * does not blink "syncing" every period.
     */
    val isSyncing: StateFlow<Boolean>
        get() = MutableStateFlow(false)

    /** Start observing + periodic reconciliation; runs one full pass first. */
    fun start()

    /** Stop observing and cancel background work. Idempotent. */
    fun stop()

    /** Request an immediate reconciliation pass (debounced/coalesced). */
    fun syncNow()
}

/**
 * Create a bridge for [vaultId] between the SAF tree at [treeUri] and
 * the engine mirror directory [mirrorDir].
 *
 * Returns null only when the URI cannot be parsed at all (or on
 * platforms without SAF). A missing/revoked persisted permission does
 * NOT return null: the returned bridge reports `saf_permission_lost`
 * via [onEvent], keeps checking every round, and resumes on its own
 * once permission is granted again.
 *
 * Events (exact strings, optionally suffixed after ':'):
 *  - `saf_synced:<n>`            a round finished, <n> actions applied
 *  - `saf_conflict:<path>`       both sides changed; SAF version was
 *                                preserved as a `.conflict-…` copy and
 *                                the mirror version won the path
 *  - `saf_permission_lost`       persisted SAF permission missing/revoked
 *  - `saf_unavailable[:<why>]`   SAF root unreachable; round aborted,
 *                                nothing deleted on either side
 *  - `saf_mass_delete_guard`     mass-delete guard tripped; round aborted
 */
expect fun createSafBridge(
    vaultId: String,
    treeUri: String,
    mirrorDir: File,
    onEvent: (String) -> Unit
): SafBridge?

/**
 * One scanned entry on either side. [path] is relative to the tree
 * root, '/'-separated, NFC-normalized, no leading slash.
 *
 * [hash] is the lower-case SHA-256 hex of the file content, or null
 * when the scanner did not hash (directories, or a file whose
 * size+mtime still match the recorded state so hashing was skipped).
 * The planner falls back to size+mtime comparison against the state
 * when [hash] is null. [modifiedMs] may be 0 when the provider does
 * not report a modification time (common for SAF documents).
 */
data class BridgeEntry(
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedMs: Long,
    val hash: String?
)

/**
 * Last-known-consistent baseline for one path: both sides held content
 * with [hash] the last time the bridge reconciled this path.
 * [safSize]/[safModifiedMs] and [mirrorSize]/[mirrorModifiedMs] are the
 * per-side size/mtime observed at that moment (the two sides rarely
 * share an mtime after a copy), used to detect changes without
 * re-hashing.
 *
 * Directories are recorded with an empty [hash] as a pure existence
 * marker: without it a single-sided directory is ambiguous (newly
 * created on one side vs. deleted on the other). Sizes/mtimes are 0
 * for directory markers.
 */
data class BridgeStateEntry(
    val hash: String,
    val safSize: Long,
    val safModifiedMs: Long,
    val mirrorSize: Long,
    val mirrorModifiedMs: Long
)

/** One planned reconciliation step. Executed in list order. */
sealed interface BridgeAction {
    val path: String

    /** SAF content wins this path; copy it into the mirror. */
    data class CopySafToMirror(override val path: String) : BridgeAction

    /** Mirror content wins this path; copy it into the SAF tree. */
    data class CopyMirrorToSaf(override val path: String) : BridgeAction

    /** Delete the mirror file (SAF deleted it, mirror had not changed). */
    data class DeleteMirror(override val path: String) : BridgeAction

    /** Delete the SAF file (mirror deleted it, SAF had not changed). */
    data class DeleteSaf(override val path: String) : BridgeAction

    /**
     * Both sides changed to different content. The SAF version is first
     * preserved as a `<name>.conflict-<timestamp><ext>` copy inside the
     * SAF tree, then the mirror version overwrites the SAF path (the
     * mirror is what the engine syncs to other devices, so it wins the
     * canonical path; nothing is lost).
     */
    data class ConflictKeepMirrorSaveSafCopy(override val path: String) : BridgeAction

    /** Create the directory in the SAF tree. */
    data class MkdirSaf(override val path: String) : BridgeAction

    /** Create the directory in the mirror. */
    data class MkdirMirror(override val path: String) : BridgeAction

    /** Remove the SAF directory; only planned when it has no children. */
    data class RemoveDirSaf(override val path: String) : BridgeAction

    /** Remove the mirror directory; only planned when it has no children. */
    data class RemoveDirMirror(override val path: String) : BridgeAction

    /**
     * Both sides already hold identical content (or the same directory);
     * only record/refresh the baseline state. [hash] is empty for
     * directory markers.
     */
    data class AdoptState(override val path: String, val hash: String) : BridgeAction

    /** Path is gone from both sides; drop its baseline state. */
    data class ForgetState(override val path: String) : BridgeAction
}

/**
 * Mass-delete guard.
 *
 * Returns true when a previously populated tree ([stateCount] >= 10
 * tracked files) suddenly shows one side empty or shrunk by more than
 * 80%. That pattern almost never means "the user deleted nearly
 * everything on one side"; it means the SAF permission was revoked,
 * the wrong/empty tree was picked, the mirror was wiped, or a provider
 * returned a truncated listing. Propagating it would delete the other
 * side's files for real.
 *
 * The executor therefore aborts the WHOLE round (including copies)
 * rather than only suppressing delete actions: with a baseline that
 * far from reality, copy decisions are equally untrustworthy (a
 * truncated listing makes surviving files look "new on one side" and
 * would resurrect files the user deleted, or overwrite newer content
 * with stale copies). Aborting preserves both sides untouched until a
 * human fixes the root cause; the guard re-evaluates every round, so
 * sync resumes by itself once the listing looks sane again.
 *
 * Known trade-off: a legitimate user deletion of >80% of tracked
 * files in one go is also blocked until the state is reset (e.g. by
 * re-picking the folder). That is deliberate — data loss is worse
 * than a stalled bridge that reports `saf_mass_delete_guard`.
 *
 * [safCount]/[mirrorCount] are file counts (directories excluded),
 * comparable to [stateCount].
 */
fun bridgeMassDeleteSuspected(stateCount: Int, safCount: Int, mirrorCount: Int): Boolean {
    if (stateCount < 10) return false
    fun collapsed(count: Int): Boolean =
        count == 0 || count * 5 < stateCount // remaining < 20% ⇒ dropped > 80%
    return collapsed(safCount) || collapsed(mirrorCount)
}

/**
 * Pure three-way planner: given the current SAF scan, mirror scan and
 * last-consistent [state], decide what to do. No I/O; the executor
 * applies the actions and updates state for the ones that succeed.
 *
 * Semantics per path, with `state.hash` as the baseline:
 *  - only SAF changed        -> [BridgeAction.CopySafToMirror]
 *  - only mirror changed     -> [BridgeAction.CopyMirrorToSaf]
 *  - both changed, same hash -> [BridgeAction.AdoptState]
 *  - both changed, different -> [BridgeAction.ConflictKeepMirrorSaveSafCopy]
 *  - one side deleted, other unchanged -> delete the other side
 *  - delete vs. modify       -> modify wins; the file is restored on
 *                               the deleting side
 *  - new file on one side    -> copy to the other side
 *  - new file on both sides  -> same hash: adopt; different: conflict
 *  - gone from both sides    -> [BridgeAction.ForgetState]
 *  - new directory one side  -> create on the other side
 *  - directory deleted one side (baseline marker present) and empty
 *    on the surviving side   -> remove it there; if it still has
 *    children, the children are reconciled first and the directory
 *    itself is revisited next round (file actions take priority)
 *
 * Change detection: a non-null [BridgeEntry.hash] is authoritative.
 * With a null hash the entry is "changed" iff its size differs from
 * the recorded per-side size, or both mtimes are known (> 0) and
 * differ. An unknown mtime (0) with matching size counts as unchanged
 * — the Android scanner hashes in that case when it matters, so a
 * null hash plus size match is a deliberate "assume same".
 *
 * When equality of two contents cannot be proven (a hash is missing
 * where the decision needs one), the planner chooses the
 * non-destructive conflict path instead of guessing.
 *
 * File<->directory type changes at one path: an empty directory
 * yields to the file (removed, then the file is copied over); a file
 * unchanged since baseline yields to a non-empty directory on the
 * other side (deleted, directory created); a changed file vs. a
 * non-empty directory is left alone (no action) rather than destroying
 * either side — it needs a human, and every other path still syncs.
 *
 * The returned list is ordered for direct execution: pre-deletes that
 * unblock a same-path create/copy first, then mkdirs shallow-to-deep,
 * copies/conflicts, file deletes, directory removals deep-to-shallow,
 * and state-only actions last.
 */
fun planBridgeSync(
    saf: Map<String, BridgeEntry>,
    mirror: Map<String, BridgeEntry>,
    state: Map<String, BridgeStateEntry>
): List<BridgeAction> {
    val actions = mutableListOf<BridgeAction>()
    val paths = (saf.keys + mirror.keys + state.keys).sorted()

    fun hasChildren(entries: Map<String, BridgeEntry>, dir: String): Boolean {
        val prefix = "$dir/"
        return entries.keys.any { it.startsWith(prefix) }
    }

    for (path in paths) {
        val s = saf[path]
        val m = mirror[path]
        val st = state[path]
        // A state entry with an empty hash is a directory existence
        // marker, not a file-content baseline.
        val fileState = st?.takeIf { it.hash.isNotEmpty() }

        when {
            // ---- both sides absent ----------------------------------
            s == null && m == null -> {
                if (st != null) actions += BridgeAction.ForgetState(path)
            }

            // ---- directory on at least one side ---------------------
            (s?.isDirectory == true || m?.isDirectory == true) &&
                !(s != null && !s.isDirectory && m != null && !m.isDirectory) -> {
                planDirectoryPath(
                    path, s, m, st, fileState,
                    safHasChildren = hasChildren(saf, path),
                    mirrorHasChildren = hasChildren(mirror, path),
                    out = actions
                )
            }

            // ---- files (either side may be absent) ------------------
            else -> planFilePath(path, s, m, fileState, actions)
        }
    }

    return orderActions(actions)
}

private fun planFilePath(
    path: String,
    s: BridgeEntry?,
    m: BridgeEntry?,
    st: BridgeStateEntry?,
    out: MutableList<BridgeAction>
) {
    if (st == null) {
        // No baseline: whatever exists is new.
        when {
            s != null && m == null -> out += BridgeAction.CopySafToMirror(path)
            s == null && m != null -> out += BridgeAction.CopyMirrorToSaf(path)
            s != null && m != null -> {
                if (s.hash != null && s.hash == m.hash) {
                    out += BridgeAction.AdoptState(path, s.hash)
                } else {
                    // Different content, or equality unprovable without
                    // hashes: preserve both via the conflict path.
                    out += BridgeAction.ConflictKeepMirrorSaveSafCopy(path)
                }
            }
        }
        return
    }

    val safChanged = s?.let { changedSince(it, st, isSaf = true) }
    val mirrorChanged = m?.let { changedSince(it, st, isSaf = false) }

    when {
        s != null && m != null -> when {
            safChanged == true && mirrorChanged == true -> {
                if (s.hash != null && s.hash == m.hash) {
                    out += BridgeAction.AdoptState(path, s.hash)
                } else {
                    out += BridgeAction.ConflictKeepMirrorSaveSafCopy(path)
                }
            }
            safChanged == true -> out += BridgeAction.CopySafToMirror(path)
            mirrorChanged == true -> out += BridgeAction.CopyMirrorToSaf(path)
            else -> {
                // Both still hold the baseline content. Refresh the
                // recorded size/mtime if either side's metadata drifted
                // (e.g. touched mtime), so later scans can skip hashing.
                val hash = s.hash ?: m.hash ?: st.hash
                if (metadataDrifted(s, st, isSaf = true) || metadataDrifted(m, st, isSaf = false)) {
                    out += BridgeAction.AdoptState(path, hash)
                }
            }
        }
        // SAF deleted it.
        s == null && m != null -> {
            if (mirrorChanged == true) {
                // Delete vs. modify: modify wins, restore into SAF.
                out += BridgeAction.CopyMirrorToSaf(path)
            } else {
                out += BridgeAction.DeleteMirror(path)
            }
        }
        // Mirror deleted it.
        s != null && m == null -> {
            if (safChanged == true) {
                out += BridgeAction.CopySafToMirror(path)
            } else {
                out += BridgeAction.DeleteSaf(path)
            }
        }
    }
}

private fun planDirectoryPath(
    path: String,
    s: BridgeEntry?,
    m: BridgeEntry?,
    st: BridgeStateEntry?,
    fileState: BridgeStateEntry?,
    safHasChildren: Boolean,
    mirrorHasChildren: Boolean,
    out: MutableList<BridgeAction>
) {
    val sDir = s?.isDirectory == true
    val mDir = m?.isDirectory == true

    when {
        sDir && mDir -> {
            // Establish/refresh the existence marker (also overwrites a
            // stale file baseline if both sides became directories).
            if (st == null || st.hash.isNotEmpty()) {
                out += BridgeAction.AdoptState(path, "")
            }
        }

        // Directory vs. file type clash.
        sDir && m != null -> planDirVsFile(
            path, dirOnSaf = true, file = m, fileState = fileState,
            dirHasChildren = safHasChildren, out = out
        )
        mDir && s != null -> planDirVsFile(
            path, dirOnSaf = false, file = s, fileState = fileState,
            dirHasChildren = mirrorHasChildren, out = out
        )

        // Directory on SAF only.
        sDir && m == null -> {
            if (st != null && st.hash.isEmpty()) {
                // Known directory, mirror deleted it. Remove on SAF
                // only once empty; children reconcile first.
                if (!safHasChildren) out += BridgeAction.RemoveDirSaf(path)
            } else {
                // New directory (or it replaced a baseline file while
                // the mirror deleted that file: modify wins).
                out += BridgeAction.MkdirMirror(path)
            }
        }

        // Directory on mirror only.
        mDir && s == null -> {
            if (st != null && st.hash.isEmpty()) {
                if (!mirrorHasChildren) out += BridgeAction.RemoveDirMirror(path)
            } else {
                out += BridgeAction.MkdirSaf(path)
            }
        }
    }
}

private fun planDirVsFile(
    path: String,
    dirOnSaf: Boolean,
    file: BridgeEntry,
    fileState: BridgeStateEntry?,
    dirHasChildren: Boolean,
    out: MutableList<BridgeAction>
) {
    val fileChanged = fileState?.let {
        changedSince(file, it, isSaf = !dirOnSaf)
    }
    when {
        !dirHasChildren -> {
            // Empty directory yields to the file.
            if (dirOnSaf) {
                out += BridgeAction.RemoveDirSaf(path)
                out += BridgeAction.CopyMirrorToSaf(path)
            } else {
                out += BridgeAction.RemoveDirMirror(path)
                out += BridgeAction.CopySafToMirror(path)
            }
        }
        fileState != null && fileChanged == false -> {
            // Baseline file was replaced by a populated directory on
            // the other side; the untouched file yields.
            if (dirOnSaf) {
                out += BridgeAction.DeleteMirror(path)
                out += BridgeAction.MkdirMirror(path)
            } else {
                out += BridgeAction.DeleteSaf(path)
                out += BridgeAction.MkdirSaf(path)
            }
        }
        else -> {
            // Changed/new file vs. populated directory: destroying
            // either side automatically would lose data. Leave this
            // path for a human; everything else still syncs.
        }
    }
}

/** Whether [entry] differs from the baseline recorded in [st]. */
private fun changedSince(entry: BridgeEntry, st: BridgeStateEntry, isSaf: Boolean): Boolean {
    entry.hash?.let { return it != st.hash }
    val recordedSize = if (isSaf) st.safSize else st.mirrorSize
    if (entry.size != recordedSize) return true
    val recordedMs = if (isSaf) st.safModifiedMs else st.mirrorModifiedMs
    // Unknown mtime on either side cannot prove a change by itself.
    return entry.modifiedMs > 0 && recordedMs > 0 && entry.modifiedMs != recordedMs
}

private fun metadataDrifted(entry: BridgeEntry, st: BridgeStateEntry, isSaf: Boolean): Boolean {
    val recordedSize = if (isSaf) st.safSize else st.mirrorSize
    val recordedMs = if (isSaf) st.safModifiedMs else st.mirrorModifiedMs
    return entry.size != recordedSize || entry.modifiedMs != recordedMs
}

/**
 * Execution order: deletes/removals that unblock a same-path
 * mkdir/copy first, mkdirs shallow-to-deep, copies and conflicts,
 * file deletes, directory removals deep-to-shallow, state-only last.
 */
private fun orderActions(actions: List<BridgeAction>): List<BridgeAction> {
    val createPaths = actions.mapNotNullTo(mutableSetOf()) {
        when (it) {
            is BridgeAction.MkdirSaf, is BridgeAction.MkdirMirror,
            is BridgeAction.CopySafToMirror, is BridgeAction.CopyMirrorToSaf,
            is BridgeAction.ConflictKeepMirrorSaveSafCopy -> it.path
            else -> null
        }
    }

    fun rank(action: BridgeAction): Int = when (action) {
        is BridgeAction.DeleteMirror, is BridgeAction.DeleteSaf,
        is BridgeAction.RemoveDirSaf, is BridgeAction.RemoveDirMirror ->
            if (action.path in createPaths) 0 else if (action is BridgeAction.RemoveDirSaf ||
                action is BridgeAction.RemoveDirMirror
            ) 4 else 3
        is BridgeAction.MkdirSaf, is BridgeAction.MkdirMirror -> 1
        is BridgeAction.CopySafToMirror, is BridgeAction.CopyMirrorToSaf,
        is BridgeAction.ConflictKeepMirrorSaveSafCopy -> 2
        is BridgeAction.AdoptState, is BridgeAction.ForgetState -> 5
    }

    fun depth(action: BridgeAction): Int = action.path.count { it == '/' }

    return actions.sortedWith(
        compareBy<BridgeAction> { rank(it) }
            .thenBy {
                // Mkdirs shallow first; removals/deletes deep first.
                when (rank(it)) {
                    0, 3, 4 -> -depth(it)
                    else -> depth(it)
                }
            }
            .thenBy { it.path }
    )
}


/**
 * Generates a unique `.conflict-<stamp>` path beside [path], preserving file
 * extensions (ignoring leading dot on dotfiles such as `.gitignore`) and
 * appending `-2`, `-3`, ... while [isTaken] reports a collision.
 */
internal fun buildSafConflictPath(
    path: String,
    stamp: String,
    isTaken: (String) -> Boolean
): String {
    val dir = path.substringBeforeLast('/', "")
    val name = path.substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var candidateName = "$base.conflict-$stamp$ext"
    var suffix = 2
    while (true) {
        val candidate = if (dir.isEmpty()) candidateName else "$dir/$candidateName"
        if (!isTaken(candidate)) return candidate
        candidateName = "$base.conflict-$stamp-${suffix++}$ext"
    }
}

/**
 * Extracts and normalizes the target filename encoded inside a SAF crash-recovery
 * temp document name (`<tempPrefix><uuid-36>-<targetName>`). Returns null if the
 * prefix/UUID separator is missing or [normalizeSegment] rejects the target name.
 */
internal fun parseSafTempTargetName(
    tempName: String,
    tempPrefix: String,
    normalizeSegment: (String) -> String?
): String? {
    if (!tempName.startsWith(tempPrefix)) return null
    val remainder = tempName.removePrefix(tempPrefix)
    if (remainder.length <= 37 || remainder[36] != '-') return null
    val rawTarget = remainder.substring(37)
    if (rawTarget.isEmpty()) return null
    return normalizeSegment(rawTarget)
}
