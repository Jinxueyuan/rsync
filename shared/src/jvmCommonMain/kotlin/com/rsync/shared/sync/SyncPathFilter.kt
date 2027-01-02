package com.rsync.shared.sync

/**
 * Shared path-filtering rules for engine scans, folder watching, and the
 * Android SAF bridge.
 *
 * Filters two categories of entries that must never be synced:
 *  1. Engine-internal root directories (`.sync-tmp`, `.rsync-state`).
 *  2. OS recycle-bin / pending-write artifacts that file managers or
 *     MediaStore place inside synced folders (e.g., Android 11+ MediaStore
 *     `.trashed-<expiry>-<name>` and `.pending-<expiry>-<name>`, Linux
 *     freedesktop `.Trash-<uid>`, Windows `$RECYCLE.BIN`).
 *
 * Normal user dotfiles (`.gitignore`, `.env`, `.obsidian/`, etc.) are NOT
 * ignored.
 */
internal object SyncPathFilter {
    private val INTERNAL_ROOT_SEGMENTS = setOf(".sync-tmp", ".rsync-state")

    /**
     * Returns true if a single path segment should be ignored.
     *
     * @param name Single filename/directory segment (no path separators).
     * @param isRootSegment True when [name] is a direct child of the vault root.
     */
    fun isIgnoredSegment(name: String, isRootSegment: Boolean): Boolean {
        if (name.isEmpty()) return false
        if (isRootSegment && name in INTERNAL_ROOT_SEGMENTS) return true
        // Android 11+ MediaStore (Scoped Storage) renames trashed/pending files
        // in-place inside the same directory to `.trashed-<ts>-<name>` or
        // `.pending-<ts>-<name>`.
        if (name.startsWith(".trashed-") || name.startsWith(".pending-")) return true
        // Linux / freedesktop trash directories (`.Trash-1000`, `.Trash`),
        // macOS per-volume trash (`.Trashes`)
        if (name == ".Trash" || name.startsWith(".Trash-") || name == ".Trashes") return true
        // Windows per-volume recycle bin directory
        if (name.equals("\$RECYCLE.BIN", ignoreCase = true)) return true
        return false
    }

    /**
     * Returns true if a vault-relative path (using `/` or `\` separators)
     * should be excluded from syncing, watching, and SAF mirroring.
     */
    fun isIgnoredRelativePath(relativePath: String): Boolean {
        if (relativePath.isEmpty()) return false
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        if (normalized.isEmpty()) return false
        val segments = normalized.split('/')
        for (i in segments.indices) {
            if (isIgnoredSegment(segments[i], isRootSegment = (i == 0))) {
                return true
            }
        }
        return false
    }
}
