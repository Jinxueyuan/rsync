package com.rsync.shared.platform

import com.rsync.shared.app.AppState
import com.rsync.shared.protocol.VaultDto
import kotlin.test.Test
import kotlin.test.assertEquals

class NotificationStatusTest {

    private val vaultA = VaultDto(id = "vault-a", name = "A")
    private val vaultB = VaultDto(id = "vault-b", name = "B")

    private fun state(
        openVaults: List<VaultDto> = listOf(vaultA),
        syncStatuses: Map<String, String> = mapOf("vault-a" to "ws:synced"),
        offline: Boolean = false,
        syncPaused: Boolean = false,
        language: String = "zh",
        syncingVaultIds: Set<String> = emptySet()
    ): AppState = AppState(
        openVaults = openVaults,
        syncStatuses = syncStatuses,
        offline = offline,
        syncPaused = syncPaused,
        language = language,
        syncingVaultIds = syncingVaultIds
    )

    @Test
    fun syncedWhenAllOpenVaultsCaughtUp() {
        assertEquals("rsync" to "已同步", deriveNotificationText(state()))
        assertEquals(
            "已同步",
            deriveNotificationText(
                state(
                    openVaults = listOf(vaultA, vaultB),
                    syncStatuses = mapOf("vault-a" to "ws:synced", "vault-b" to "ws:synced")
                )
            ).second
        )
    }

    @Test
    fun syncingWhilePreparingConnectingOrTransferring() {
        for (raw in listOf(
            "preparing",
            "ws:connecting",
            // Socket up but catch-up not confirmed yet.
            "ws:connected",
            "started:A",
            "sync_now:A",
            "full_resync_started:cursor_expired",
            // Just opened, no engine event yet.
            ""
        )) {
            assertEquals(
                "同步中…",
                deriveNotificationText(state(syncStatuses = mapOf("vault-a" to raw))).second,
                "raw status: $raw"
            )
        }
        // One syncing vault is enough even if another is caught up.
        assertEquals(
            "同步中…",
            deriveNotificationText(
                state(
                    openVaults = listOf(vaultA, vaultB),
                    syncStatuses = mapOf("vault-a" to "ws:synced", "vault-b" to "preparing")
                )
            ).second
        )
    }

    @Test
    fun pausedWinsOverEverything() {
        assertEquals(
            "已暂停",
            deriveNotificationText(
                state(
                    syncPaused = true,
                    offline = true,
                    syncStatuses = mapOf("vault-a" to "conflict:a.txt -> a (conflict).txt")
                )
            ).second
        )
    }

    @Test
    fun offlineWhenSessionUnreachable() {
        assertEquals("离线，等待网络恢复", deriveNotificationText(state(offline = true)).second)
        // Offline also wins over "nothing open yet": the session exists,
        // the network is the blocker.
        assertEquals(
            "离线，等待网络恢复",
            deriveNotificationText(state(offline = true, openVaults = emptyList())).second
        )
    }

    @Test
    fun waitingForUnlockWhenNoVaultOpen() {
        assertEquals(
            "等待解锁，打开 rsync 后开始同步",
            deriveNotificationText(state(openVaults = emptyList(), syncStatuses = emptyMap())).second
        )
    }

    @Test
    fun conflictNeedsAttention() {
        assertEquals(
            "存在冲突，打开 rsync 处理",
            deriveNotificationText(
                state(syncStatuses = mapOf("vault-a" to "conflict:a.txt -> a (conflict).txt"))
            ).second
        )
        assertEquals(
            "存在冲突，打开 rsync 处理",
            deriveNotificationText(
                state(syncStatuses = mapOf("vault-a" to "delete_conflict:a.txt"))
            ).second
        )
        // Conflict outranks an in-progress transfer in another vault.
        assertEquals(
            "存在冲突，打开 rsync 处理",
            deriveNotificationText(
                state(
                    openVaults = listOf(vaultA, vaultB),
                    syncStatuses = mapOf(
                        "vault-a" to "uploaded:notes.txt",
                        "vault-b" to "conflict:b.txt -> b (conflict).txt"
                    )
                )
            ).second
        )
    }

    @Test
    fun errorForFailuresAndMissingRoot() {
        for (raw in listOf(
            "upload_failed:notes.txt:boom",
            "pull_failed:boom",
            "root_missing:/data/vault:tracked=3",
            "root_unreadable:/data/vault:tracked=3",
            "quota_exceeded:used=10:quota=10",
            "ws:error:500"
        )) {
            assertEquals(
                "同步出错，打开 rsync 查看详情",
                deriveNotificationText(state(syncStatuses = mapOf("vault-a" to raw))).second,
                "raw status: $raw"
            )
        }
    }

    @Test
    fun staleStatusOfClosedVaultIsIgnored() {
        // vault-b is closed; its leftover conflict must not pin the
        // notification while the only open vault is synced.
        assertEquals(
            "已同步",
            deriveNotificationText(
                state(
                    syncStatuses = mapOf(
                        "vault-a" to "ws:synced",
                        "vault-b" to "conflict:b.txt -> b (conflict).txt"
                    )
                )
            ).second
        )
    }

    @Test
    fun syncingWhileActivityRunningDespiteSyncedEvent() {
        // Regression: notification read "已同步" while sync_now /
        // upload work was still queued or running, because only the
        // last event string was consulted.
        assertEquals(
            "同步中…",
            deriveNotificationText(
                state(syncingVaultIds = setOf("vault-a"))
            ).second
        )
        // Activity in a closed vault does not count.
        assertEquals(
            "已同步",
            deriveNotificationText(
                state(syncingVaultIds = setOf("vault-b"))
            ).second
        )
        // A retry in flight supersedes the stale failure event.
        assertEquals(
            "同步中…",
            deriveNotificationText(
                state(
                    syncStatuses = mapOf("vault-a" to "pull_failed:boom"),
                    syncingVaultIds = setOf("vault-a")
                )
            ).second
        )
    }

    @Test
    fun completionEventsAloneMeanSynced() {
        // uploaded:/downloaded: are emitted as files finish; without
        // running activity they must not pin "syncing" forever.
        for (raw in listOf(
            "uploaded:notes.txt",
            "downloaded:notes.txt",
            "deleted:notes.txt",
            "renamed:a.txt -> b.txt",
            "merged:notes.txt"
        )) {
            assertEquals(
                "已同步",
                deriveNotificationText(state(syncStatuses = mapOf("vault-a" to raw))).second,
                "raw status: $raw"
            )
        }
    }

    @Test
    fun englishTextWhenLanguageIsEn() {
        assertEquals(
            "rsync" to "Synced",
            deriveNotificationText(state(language = "en"))
        )
        assertEquals(
            "Paused",
            deriveNotificationText(state(language = "en", syncPaused = true)).second
        )
    }
}
