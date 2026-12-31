package com.rsync.shared.sync

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

data class TextHunk(val start: Int, val end: Int, val replacement: List<String>)

object ThreeWayMerge {
    private const val MAX_LCS_CELLS = 4_000_000L

    /**
     * Strict UTF-8 decode for merge eligibility, or null when [bytes] is
     * not clean UTF-8 text. GBK / Latin-1 / other legacy encodings decode
     * "successfully" under a lenient decoder only by replacing invalid
     * sequences with U+FFFD, so merging them as UTF-8 would silently
     * corrupt the file; callers must fall back to a conflict copy when
     * this returns null. NUL and C0 controls other than tab/CR/LF/FF are
     * also rejected (binary content that happens to be valid UTF-8).
     * A UTF-8 BOM decodes to U+FEFF and round-trips on re-encode.
     */
    fun decodeUtf8Strict(bytes: ByteArray): String? {
        val decoded = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        for (ch in decoded) {
            if (ch == '\u0000' || (ch < ' ' && ch != '\t' && ch != '\n' && ch != '\r' && ch != '\u000C') ||
                ch == '\u007F'
            ) {
                return null
            }
        }
        return decoded
    }

    /** True only for strict UTF-8 text (see [decodeUtf8Strict]). */
    fun isProbablyText(bytes: ByteArray): Boolean = decodeUtf8Strict(bytes) != null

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
        // Trim the common prefix/suffix before the O(n*m) LCS: a one-line
        // edit in a 100k-line file otherwise exceeds MAX_LCS_CELLS and
        // the merge is refused even though the changed region is tiny.
        // Hunk offsets below are shifted back by [prefix].
        var prefix = 0
        val minSize = minOf(base.size, other.size)
        while (prefix < minSize && base[prefix] == other[prefix]) prefix++
        var suffix = 0
        while (suffix < minSize - prefix &&
            base[base.size - 1 - suffix] == other[other.size - 1 - suffix]
        ) {
            suffix++
        }
        val baseMid = base.subList(prefix, base.size - suffix)
        val otherMid = other.subList(prefix, other.size - suffix)
        if (baseMid.isEmpty() && otherMid.isEmpty()) return emptyList()
        val n = baseMid.size
        val m = otherMid.size
        if (n.toLong() * m.toLong() > MAX_LCS_CELLS) return null
        val dp = IntArray((n + 1) * (m + 1))
        val width = m + 1
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i * width + j] = if (baseMid[i] == otherMid[j]) {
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
            if (i < n && j < m && baseMid[i] == otherMid[j]) {
                i++
                j++
                continue
            }
            val startBase = i
            var removal = 0
            val addition = mutableListOf<String>()
            while (i < n || j < m) {
                if (i < n && j < m && baseMid[i] == otherMid[j]) break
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
                    addition.add(otherMid[j])
                    j++
                }
            }
            hunks.add(TextHunk(prefix + startBase, prefix + startBase + removal, addition))
        }
        return hunks
    }
}
