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
 * 5. error — an open vault reported a failure / missing root / quota
 *    problem; the engine keeps retrying, details live in the app.
 * 6. syncing — an open vault is preparing, connecting, or transferring.
 * 7. synced — every open vault is caught up (`ws:synced` / `ws:connected`
 *    is not enough on its own: `connected` is transient, see below).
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

    val syncing = statuses.any { status ->
        when {
            // No event yet for a just-opened vault: it is still preparing.
            status.isBlank() -> true
            status == "preparing" -> true
            // `ws:connected` only means the socket is up; catch-up may
            // still be running. `ws:synced` is the caught-up signal.
            status == "ws:connecting" || status == "ws:connected" -> true
            status.startsWith("started:") -> true
            status.startsWith("uploaded:") || status.startsWith("downloaded:") ||
                status.startsWith("deleted:") || status.startsWith("renamed:") ||
                status.startsWith("merged:") -> true
            else -> false
        }
    }
    if (syncing) return text("同步中…", "Syncing…")

    return text("已同步", "Synced")
}
