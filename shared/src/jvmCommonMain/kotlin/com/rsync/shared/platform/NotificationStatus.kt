package com.rsync.shared.platform

import com.rsync.shared.app.AppState

/**
 * Pure derivation of the persistent foreground-service notification text
 * from [AppState]. Kept in jvmCommon (no Android types) so the priority
 * rules are unit-testable on desktop; the Android service only renders
 * the returned (title, body) pair.
 *
 * Priority, highest first:
 * 1. paused — the user explicitly paused; nothing else matters until resume.
 * 2. offline — a stored session exists but the server is unreachable.
 * 3. waiting for unlock — no vault is open (not signed in, no stored key,
 *    or passphrase required on start); background sync cannot proceed
 *    until the user opens the app and unlocks.
 * 4. conflict — at least one open vault reported a conflict that needs
 *    the user's attention in the app.
 * 5. syncing — sync work is queued/running for an open vault
 *    ([AppState.syncingVaultIds], the authoritative signal), or the
 *    last event says preparing/connecting/sync-now. Ranked above
 *    error: a retry in flight supersedes the stale failure event
 *    that preceded it; if it fails again the activity ends and the
 *    error surfaces.
 * 6. error — an open vault reported a failure / missing root / quota
 *    problem and no retry is currently running.
 * 7. synced — every open vault is caught up and no work is queued
 *    or running.
 *
 * Raw per-vault statuses are the engine event strings stored in
 * [AppState.syncStatuses] (e.g. `preparing`, `ws:synced`,
 * `uploaded:notes.txt`, `conflict:a.txt -> a (conflict).txt`). Only
 * statuses of currently open vaults are considered, so a stale entry for
 * a closed vault can never pin the notification to a wrong state.
 */
fun deriveNotificationText(state: AppState): Pair<String, String> {
    val en = state.language == "en"
    fun text(zh: String, english: String): Pair<String, String> =
        "rsync" to if (en) english else zh

    if (state.syncPaused) return text("已暂停", "Paused")
    if (state.offline) return text("离线，等待网络恢复", "Offline, waiting for network")
    if (state.openVaults.isEmpty()) {
        return text("等待解锁，打开 rsync 后开始同步", "Waiting for unlock, open rsync to sync")
    }

    val statuses = state.openVaults.map { state.syncStatuses[it.id].orEmpty() }

    val conflicts = statuses.count {
        it.startsWith("conflict:") || it.startsWith("delete_conflict:")
    }
    if (conflicts > 0) {
        return text(
            "存在冲突，打开 rsync 处理",
            "Conflicts need attention, open rsync"
        )
    }

    // Authoritative activity signal first: queued/running pull, push,
    // scan, sync-now or SAF bridge work. The last-event string alone
    // cannot express this — `sync_now:<vault>` used to fall through
    // to "synced", and `ws:synced` can arrive while an upload batch
    // is still running.
    val activitySyncing = state.openVaults.any { it.id in state.syncingVaultIds }
    val eventSyncing = statuses.any { status ->
        when {
            // No event yet for a just-opened vault: it is still preparing.
            status.isBlank() -> true
            status == "preparing" -> true
            // `ws:connected` only means the socket is up; catch-up may
            // still be running. `ws:synced` is the caught-up signal.
            status == "ws:connecting" || status == "ws:connected" -> true
            status.startsWith("started:") -> true
            // Explicit sync request whose work has not finished yet.
            status.startsWith("sync_now:") -> true
            status.startsWith("full_resync_started:") -> true
            // Completion events (uploaded:/downloaded:/deleted:/
            // renamed:/merged:) deliberately do NOT imply syncing:
            // they are emitted as each file finishes and would pin
            // the notification to "syncing" after the batch ends.
            // In-flight transfers are covered by syncingVaultIds.
            else -> false
        }
    }
    if (activitySyncing || eventSyncing) return text("同步中…", "Syncing…")

    val hasError = statuses.any { status ->
        status.startsWith("root_missing") ||
            status.startsWith("root_unreadable") ||
            status.startsWith("scan_delete_aborted") ||
            status.startsWith("quota_exceeded") ||
            status.startsWith("ws:error") ||
            status.substringBefore(':').endsWith("_failed")
    }
    if (hasError) {
        return text(
            "同步出错，打开 rsync 查看详情",
            "Sync error, open rsync for details"
        )
    }

    return text("已同步", "Synced")
}
