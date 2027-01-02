package com.rsync.shared.sync

/** A tracked file that vanished from disk (rename/delete candidate). */
internal data class DisappearedFile(
    val path: String,
    val fileId: String,
    val wholeSha256: String,
    val sizeBytes: Long
)

/** An untracked file that appeared on disk (rename/create candidate). */
internal data class AppearedFile(
    val path: String,
    val wholeSha256: String,
    val sizeBytes: Long
)

/**
 * One file-level mapping inferred from a directory rename: the tracked
 * [fileId] at [oldPath] now lives at [newPath] under the renamed prefix
 * ([oldPrefix] -> [newPrefix]). [contentChanged] files additionally need
 * a normal content upload after the rename commit.
 */
internal data class DirectoryRenamePair(
    val oldPath: String,
    val newPath: String,
    val fileId: String,
    val contentChanged: Boolean,
    val oldPrefix: String,
    val newPrefix: String
)

/**
 * Infers directory renames from "old prefix disappeared + new prefix
 * appeared" evidence, conservatively: a wrong mapping would attribute
 * one file's history to another, so anything not firmly anchored falls
 * back to the pre-existing delete + create behaviour.
 *
 * A candidate prefix pair (oldPrefix -> newPrefix, both non-empty, so
 * plain file renames and moves to/from the root are out of scope) is
 * anchored by files whose relative path under the prefix is identical
 * on both sides AND whose whole-file hash matches exactly. Candidates
 * are taken greedily, strongest anchor first (most exact matches, then
 * most counterparts present, then fewest missing/extra files, then the
 * topmost prefix). Two equally strong candidates that would pair the
 * same old or new file differently (e.g. two deleted directories with
 * identical contents and one created directory) are both rejected as
 * ambiguous instead of guessing.
 *
 * Within an accepted prefix pair:
 *  - exact-hash counterparts always map (fileId preserved, no upload);
 *  - a counterpart whose content changed maps only under a strong
 *    anchor (at least two exact matches and more exact than changed),
 *    because a single coincidental exact match (a boilerplate LICENSE,
 *    say) must not pull unrelated changed files onto tracked fileIds;
 *    a lone changed file with no exact anchor never maps;
 *  - old files with no counterpart and new files with no counterpart
 *    are left unmapped: the caller deletes/uploads them individually
 *    (partial correspondence falls back per file, not per directory).
 *
 * Empty directories have no files and therefore never map; they are not
 * synced at all. A rename onto a path already tracked by another active
 * file cannot map either: such paths are not "appeared" (the caller
 * only passes untracked paths), so the old side falls back to delete.
 */
internal fun detectDirectoryRenames(
    disappeared: List<DisappearedFile>,
    appeared: List<AppearedFile>
): List<DirectoryRenamePair> {
    if (disappeared.isEmpty() || appeared.isEmpty()) return emptyList()
    val disappearedByPath = disappeared.associateBy { it.path }
    val appearedByPath = appeared.associateBy { it.path }

    class Candidate(val oldPrefix: String, val newPrefix: String) {
        // oldPath -> newPath for hash-exact counterparts.
        val exact = linkedMapOf<String, String>()
        // oldPath -> newPath for counterparts present but content-changed.
        val changed = linkedMapOf<String, String>()
        var missingOld = 0
        var extraNew = 0
        val score: List<Int>
            get() = listOf(exact.size, exact.size + changed.size, -(missingOld + extraNew))
    }

    // Seed candidates from hash-exact pairs sharing a relative-path
    // suffix. Every suffix length that leaves a non-empty prefix on
    // both sides yields a candidate (dir -> renamed as well as
    // dir/sub -> renamed/sub); scoring prefers the pair that explains
    // the most files, i.e. the actual renamed directory.
    val appearedByHash = appeared
        .filter { it.wholeSha256.isNotEmpty() }
        .groupBy { it.wholeSha256 }
    val candidates = linkedMapOf<Pair<String, String>, Candidate>()
    for (old in disappeared) {
        if (old.wholeSha256.isEmpty()) continue
        val oldSegments = old.path.split('/')
        for (new in appearedByHash[old.wholeSha256].orEmpty()) {
            if (new.sizeBytes != old.sizeBytes || new.path == old.path) continue
            val newSegments = new.path.split('/')
            val maxRel = minOf(oldSegments.size, newSegments.size) - 1
            var rel = 0
            while (rel < maxRel &&
                oldSegments[oldSegments.size - 1 - rel] == newSegments[newSegments.size - 1 - rel]
            ) {
                rel++
                val oldPrefix = oldSegments.dropLast(rel).joinToString("/")
                val newPrefix = newSegments.dropLast(rel).joinToString("/")
                if (oldPrefix == newPrefix) continue
                candidates.getOrPut(oldPrefix to newPrefix) { Candidate(oldPrefix, newPrefix) }
                    .exact[old.path] = new.path
            }
        }
    }
    if (candidates.isEmpty()) return emptyList()

    // Classify every file under each candidate prefix.
    for (candidate in candidates.values) {
        val oldHead = candidate.oldPrefix + "/"
        val newHead = candidate.newPrefix + "/"
        for (old in disappeared) {
            if (!old.path.startsWith(oldHead) || old.path in candidate.exact) continue
            val counterpart = candidate.newPrefix + old.path.removePrefix(candidate.oldPrefix)
            if (counterpart in appearedByPath) {
                candidate.changed[old.path] = counterpart
            } else {
                candidate.missingOld++
            }
        }
        for (new in appeared) {
            if (!new.path.startsWith(newHead)) continue
            val counterpart = candidate.oldPrefix + new.path.removePrefix(candidate.newPrefix)
            if (counterpart !in disappearedByPath) candidate.extraNew++
        }
    }

    fun conflicts(a: Candidate, b: Candidate): Boolean {
        // Same pairing via different prefixes (dir vs dir/sub) is not a
        // conflict; pairing a shared old/new file differently is.
        for ((oldPath, newPath) in a.exact) {
            val otherNew = b.exact[oldPath]
            if (otherNew != null && otherNew != newPath) return true
        }
        val bNewToOld = b.exact.entries.associate { (o, n) -> n to o }
        for ((oldPath, newPath) in a.exact) {
            val otherOld = bNewToOld[newPath]
            if (otherOld != null && otherOld != oldPath) return true
        }
        return false
    }

    val sorted = candidates.values.sortedWith(
        compareByDescending<Candidate> { it.score[0] }
            .thenByDescending { it.score[1] }
            .thenByDescending { it.score[2] }
            .thenBy { it.oldPrefix.count { c -> c == '/' } }
            .thenBy { it.newPrefix.count { c -> c == '/' } }
            .thenBy { it.oldPrefix }
            .thenBy { it.newPrefix }
    )
    // Equally strong conflicting candidates are ambiguous: reject both
    // rather than guess which directory became which.
    val ambiguous = mutableSetOf<Candidate>()
    for (i in sorted.indices) {
        for (j in i + 1 until sorted.size) {
            if (sorted[i].score != sorted[j].score) break
            if (conflicts(sorted[i], sorted[j])) {
                ambiguous.add(sorted[i])
                ambiguous.add(sorted[j])
            }
        }
    }

    val claimedOld = mutableMapOf<String, String>() // oldPath -> newPath
    val claimedNew = mutableMapOf<String, String>() // newPath -> oldPath
    val result = mutableListOf<DirectoryRenamePair>()
    for (candidate in sorted) {
        if (candidate in ambiguous) continue
        // Skip candidates whose exact pairs were already claimed with a
        // different pairing (a stronger prefix won those files), and
        // candidates fully subsumed by an accepted one (same pairing).
        val freshExact = candidate.exact.filter { (oldPath, newPath) ->
            claimedOld[oldPath] == null && claimedNew[newPath] == null
        }
        if (freshExact.isEmpty()) continue
        if (freshExact.size != candidate.exact.size) continue
        val includeChanged = candidate.exact.size >= 2 &&
            candidate.exact.size > candidate.changed.size
        val pairs = mutableListOf<DirectoryRenamePair>()
        for ((oldPath, newPath) in candidate.exact) {
            pairs.add(
                DirectoryRenamePair(
                    oldPath, newPath, disappearedByPath.getValue(oldPath).fileId,
                    contentChanged = false, candidate.oldPrefix, candidate.newPrefix
                )
            )
        }
        if (includeChanged) {
            for ((oldPath, newPath) in candidate.changed) {
                if (claimedOld[oldPath] != null || claimedNew[newPath] != null) continue
                pairs.add(
                    DirectoryRenamePair(
                        oldPath, newPath, disappearedByPath.getValue(oldPath).fileId,
                        contentChanged = true, candidate.oldPrefix, candidate.newPrefix
                    )
                )
            }
        }
        for (pair in pairs) {
            claimedOld[pair.oldPath] = pair.newPath
            claimedNew[pair.newPath] = pair.oldPath
            result.add(pair)
        }
    }
    return result
}

