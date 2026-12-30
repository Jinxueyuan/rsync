package com.rsync.shared.sync

data class TextHunk(val start: Int, val end: Int, val replacement: List<String>)

object ThreeWayMerge {
    private const val MAX_LCS_CELLS = 4_000_000L

    fun isProbablyText(bytes: ByteArray): Boolean {
        val check = minOf(bytes.size, 8192)
        for (i in 0 until check) {
            if (bytes[i].toInt() == 0) return false
        }
        return true
    }

    /**
     * Line-based three-way merge. Returns null if both sides edited overlapping regions
     * or if the inputs are too large for the LCS diff.
     */
    fun merge(base: String, local: String, remote: String): String? {
        val baseLines = splitLines(base)
        val localLines = splitLines(local)
        val remoteLines = splitLines(remote)
        val localHunks = diffHunks(baseLines, localLines) ?: return null
        val remoteHunks = diffHunks(baseLines, remoteLines) ?: return null
        if (localHunks.isEmpty()) return remote
        if (remoteHunks.isEmpty()) return local

        val all = mutableListOf<TextHunk>()
        all.addAll(localHunks)
        all.addAll(remoteHunks)
        val merged = mutableListOf<TextHunk>()

        for (candidate in all) {
            val duplicate = merged.any {
                it.start == candidate.start && it.end == candidate.end && it.replacement == candidate.replacement
            }
            if (duplicate) continue
            val conflicts = merged.any { overlaps(it, candidate) }
            if (conflicts) return null
            merged.add(candidate)
        }
        merged.sortWith(compareBy({ it.start }, { it.end }))

        val out = StringBuilder()
        var cursor = 0
        for (hunk in merged) {
            if (hunk.start < cursor) return null
            for (i in cursor until hunk.start) out.append(baseLines[i])
            for (line in hunk.replacement) out.append(line)
            cursor = hunk.end
        }
        for (i in cursor until baseLines.size) out.append(baseLines[i])
        return out.toString()
    }

    private fun overlaps(a: TextHunk, b: TextHunk): Boolean {
        val aEmpty = a.start == a.end
        val bEmpty = b.start == b.end
        if (aEmpty && bEmpty) return a.start == b.start && a.replacement != b.replacement
        if (aEmpty) return b.start < a.start && a.start < b.end
        if (bEmpty) return a.start < b.start && b.start < a.end
        return maxOf(a.start, b.start) < minOf(a.end, b.end)
    }

    private fun splitLines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var start = 0
        for (i in text.indices) {
            if (text[i] == '\n') {
                lines.add(text.substring(start, i + 1))
                start = i + 1
            }
        }
        if (start < text.length) lines.add(text.substring(start))
        return lines
    }

    private fun diffHunks(base: List<String>, other: List<String>): List<TextHunk>? {
        val n = base.size
        val m = other.size
        if (n.toLong() * m.toLong() > MAX_LCS_CELLS) return null
        val dp = IntArray((n + 1) * (m + 1))
        val width = m + 1
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i * width + j] = if (base[i] == other[j]) {
                    dp[(i + 1) * width + (j + 1)] + 1
                } else {
                    maxOf(dp[(i + 1) * width + j], dp[i * width + (j + 1)])
                }
            }
        }
        val hunks = mutableListOf<TextHunk>()
        var i = 0
        var j = 0
        while (i < n || j < m) {
            if (i < n && j < m && base[i] == other[j]) {
                i++
                j++
                continue
            }
            val startBase = i
            var removal = 0
            val addition = mutableListOf<String>()
            while (i < n || j < m) {
                if (i < n && j < m && base[i] == other[j]) break
                val advanceBase = when {
                    i >= n -> false
                    j >= m -> true
                    dp[(i + 1) * width + j] >= dp[i * width + (j + 1)] -> true
                    else -> false
                }
                if (advanceBase) {
                    i++
                    removal++
                } else {
                    addition.add(other[j])
                    j++
                }
            }
            hunks.add(TextHunk(startBase, startBase + removal, addition))
        }
        return hunks
    }
}
