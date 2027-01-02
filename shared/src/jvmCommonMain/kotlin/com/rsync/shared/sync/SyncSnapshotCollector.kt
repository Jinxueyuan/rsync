package com.rsync.shared.sync

import com.rsync.shared.network.ApiClient
import com.rsync.shared.protocol.SnapshotFileItem

/**
 * Paginates `/snapshot` for full resync and validates protocol §4.6
 * pagination invariants (non-negative monotonic `snapshot_cursor`,
 * strictly increasing non-empty unique `file_id`, page-size cap,
 * consistent `has_more` / `next_after_file_id`).
 */
internal object SyncSnapshotCollector {
    const val PAGE_LIMIT = 200
    const val MAX_PAGES = 100_000

    suspend fun collect(
        api: ApiClient,
        vaultId: String,
        onCollected: (fileCount: Int, cursor: Long, pages: Int) -> Unit
    ): Pair<Long, List<SnapshotFileItem>> {
        val files = mutableListOf<SnapshotFileItem>()
        val seen = mutableSetOf<String>()
        var afterFileId: String? = null
        var snapshotCursor: Long? = null
        var pages = 0
        while (true) {
            if (++pages > MAX_PAGES) {
                throw IllegalStateException(
                    "snapshot pagination exceeded $MAX_PAGES pages"
                )
            }
            val page = api.snapshot(vaultId, afterFileId, PAGE_LIMIT)
            if (page.snapshotCursor < 0) {
                throw IllegalStateException(
                    "snapshot_cursor negative: ${page.snapshotCursor}"
                )
            }
            val firstCursor = snapshotCursor
            if (firstCursor == null) {
                snapshotCursor = page.snapshotCursor
            } else if (page.snapshotCursor < firstCursor) {
                throw IllegalStateException(
                    "snapshot_cursor regressed: $firstCursor -> ${page.snapshotCursor}"
                )
            }
            if (page.files.size > PAGE_LIMIT) {
                throw IllegalStateException(
                    "snapshot page size ${page.files.size} exceeds limit $PAGE_LIMIT"
                )
            }
            var previousFileId = afterFileId
            for (item in page.files) {
                if (item.fileId.isEmpty()) {
                    throw IllegalStateException("snapshot file with empty file_id")
                }
                if (previousFileId != null && item.fileId <= previousFileId) {
                    throw IllegalStateException(
                        "snapshot file_id not strictly increasing: " +
                            "$previousFileId -> ${item.fileId}"
                    )
                }
                if (!seen.add(item.fileId)) {
                    throw IllegalStateException(
                        "snapshot duplicate file_id: ${item.fileId}"
                    )
                }
                previousFileId = item.fileId
                files.add(item)
            }
            if (!page.hasMore) {
                if (page.nextAfterFileId != null) {
                    throw IllegalStateException(
                        "snapshot next_after_file_id set on final page: " +
                            page.nextAfterFileId
                    )
                }
                break
            }
            if (page.files.isEmpty()) {
                throw IllegalStateException(
                    "snapshot empty page with has_more after $afterFileId"
                )
            }
            val next = page.nextAfterFileId
                ?: throw IllegalStateException(
                    "snapshot has_more without next_after_file_id"
                )
            if (next != page.files.last().fileId) {
                throw IllegalStateException(
                    "snapshot next_after_file_id $next != last file_id " +
                        page.files.last().fileId
                )
            }
            afterFileId = next
        }
        val cursor = snapshotCursor
        onCollected(files.size, cursor, pages)
        return cursor to files
    }
}
