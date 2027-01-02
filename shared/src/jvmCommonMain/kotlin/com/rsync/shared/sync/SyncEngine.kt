package com.rsync.shared.sync

import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.EncryptedMetaPlain
import com.rsync.shared.db.ChunkRef
import com.rsync.shared.db.LocalSyncState
import com.rsync.shared.db.SyncDatabase
import com.rsync.shared.db.VaultCursor
import com.rsync.shared.db.decodeChunks
import com.rsync.shared.db.encodeChunks
import com.rsync.shared.network.ApiClient
import com.rsync.shared.network.ApiException
import com.rsync.shared.nowMillis
import com.rsync.shared.platform.FolderWatcher
import com.rsync.shared.platform.WsClient
import com.rsync.shared.protocol.ChangeItem
import com.rsync.shared.protocol.CommitMutation
import com.rsync.shared.protocol.CommitRequest
import com.rsync.shared.protocol.SnapshotFileItem
import com.rsync.shared.protocol.newFileId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Wire overhead per chunk: 1 version byte + 24 nonce + 16 Poly1305 tag. */
internal const val CHUNK_WIRE_OVERHEAD_BYTES = 41

/**
 * Download integrity gate, checked before any blob is fetched and again
 * per chunk while streaming to disk. A change that fails here is
 * rejected wholesale: nothing is written to the target path and no
 * state is recorded (the pull loop then treats it as a poison change
 * and skips it instead of wedging on it forever).
 *
 * Rules: chunk count equals the number of plaintext hashes in the
 * (encrypted, authenticated) meta; the count also matches
 * ceil(plainSizeBytes / CHUNK_SIZE); every plaintext hash is present
 * and well-formed. Per-chunk length/hash checks happen in
 * [SyncEngine.downloadToTempFile].
 */
internal fun validateDownloadMeta(change: ChangeItem, meta: EncryptedMetaPlain) {
    if (meta.plainSizeBytes < 0) {
        throw IllegalStateException("negative plainSizeBytes ${meta.plainSizeBytes} for ${change.fileId}")
    }
    val chunks = change.chunks
        ?: throw IllegalStateException("purged snapshot (null chunks) for ${change.fileId}")
    if (chunks.size != meta.chunkPlainHashes.size) {
        throw IllegalStateException(
            "chunk count ${chunks.size} != chunkPlainHashes ${meta.chunkPlainHashes.size} " +
                "for ${change.fileId}"
        )
    }
    val expectedChunks = if (meta.plainSizeBytes == 0L) {
        0
    } else {
        ((meta.plainSizeBytes + E2eeEngine.CHUNK_SIZE - 1) / E2eeEngine.CHUNK_SIZE).toInt()
    }
    if (chunks.size != expectedChunks) {
        throw IllegalStateException(
            "chunk count ${chunks.size} != expected $expectedChunks " +
                "for plainSizeBytes=${meta.plainSizeBytes} file=${change.fileId}"
        )
    }
    for ((index, hash) in meta.chunkPlainHashes.withIndex()) {
        if (!isSha256Hex(hash)) {
            throw IllegalStateException("missing/invalid chunk plaintext hash at index $index for ${change.fileId}")
        }
    }
    for ((index, hash) in chunks.withIndex()) {
        if (!isSha256Hex(hash)) {
            throw IllegalStateException("missing/invalid chunk ciphertext hash at index $index for ${change.fileId}")
        }
    }
}

internal fun isSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

/** Expected plaintext length of chunk [index] in a file of [plainSizeBytes]. */
internal fun expectedChunkPlainSize(plainSizeBytes: Long, index: Int): Int {
    val remaining = plainSizeBytes - index.toLong() * E2eeEngine.CHUNK_SIZE
    return remaining.coerceIn(0L, E2eeEngine.CHUNK_SIZE.toLong()).toInt()
}

/**
 * Server hard limit for the `encrypted_meta` field (protocol section
 * 1.4): 65,536 chars. The meta plaintext JSON carries one 64-char hex
 * hash per 2 MiB chunk, so this caps a single file at ~731 chunks
 * (~1.43 GiB) no matter what the chunk-reference limit (65,536 per
 * mutation) would otherwise allow. Files past the cap can never
 * commit; they must be rejected locally before hashing/uploading
 * chunks for a commit the server is guaranteed to refuse.
 */
internal const val MAX_ENCRYPTED_META_CHARS = 65_536

/** Number of 2 MiB chunks a file of [plainSizeBytes] splits into. */
internal fun chunkCountForSize(plainSizeBytes: Long): Long =
    if (plainSizeBytes <= 0L) {
        0L
    } else {
        (plainSizeBytes + E2eeEngine.CHUNK_SIZE - 1L) / E2eeEngine.CHUNK_SIZE
    }

/**
 * Exact length (chars) of the wire `encrypted_meta` for a meta with
 * [chunkCount] chunk hashes: plaintext JSON
 * `{"client_mtime_ms":<digits>,"plain_size_bytes":<digits>,"chunk_plain_hashes":["<64 hex>",...]}`
 * (64 chars of template + 67 chars per hash including quotes/comma),
 * wrapped in the 41-byte AEAD envelope (version + nonce + tag) and
 * base64url-encoded without padding.
 */
internal fun encryptedMetaChars(
    chunkCount: Long,
    clientMtimeMs: Long,
    plainSizeBytes: Long
): Long {
    val templateChars = 64L
    val digits = clientMtimeMs.toString().length + plainSizeBytes.toString().length
    val hashChars = if (chunkCount <= 0L) 0L else chunkCount * 67L - 1L
    val plainBytes = templateChars + digits + hashChars
    val envelopeBytes = plainBytes + CHUNK_WIRE_OVERHEAD_BYTES
    val padding = (3L - envelopeBytes % 3L) % 3L
    return (envelopeBytes + 2L) / 3L * 4L - padding
}

/** True when a file of [plainSizeBytes] can never commit under the meta cap. */
internal fun exceedsEncryptedMetaLimit(plainSizeBytes: Long, clientMtimeMs: Long): Boolean =
    encryptedMetaChars(chunkCountForSize(plainSizeBytes), clientMtimeMs, plainSizeBytes) >
        MAX_ENCRYPTED_META_CHARS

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

/**
 * Three-way realtime sync engine implementing the protocol state machine:
 * local disk + Room snapshot + decrypted remote deltas.
 *
 * Memory profile (P1): uploads stream the file in two passes (hash/plan,
 * then encrypt+upload only the chunks the server is missing) and
 * downloads stream decrypted chunks into a temp file with bounded
 * parallelism, so peak memory is O(parallelism * CHUNK_SIZE) instead of
 * O(file size). The two-pass upload trades a second local read (and a
 * second hash) for never holding plaintext chunks or ciphertext wires
 * for the whole file; a temp-file spool of encrypted chunks would avoid
 * the re-read but would write the whole ciphertext to disk even when
 * most chunks turn out to be reusable/missing-check hits.
 */
class SyncEngine(
    val vaultId: String,
    val vaultName: String,
    val rootDir: File,
    val deviceId: String,
    private val api: ApiClient,
    private val db: SyncDatabase,
    vaultKey: ByteArray,
    private val onEvent: (String) -> Unit = {},
    /**
     * Queued-or-running sync work count (initial sync, pull, local
     * batch/push, scan, sync-now). Fires on every change; 0 means the
     * engine is idle. The controller mirrors this into
     * AppState.syncingVaultIds for the FGS notification — the last
     * [onEvent] string alone cannot express "still working".
     */
    private val onActivityChanged: (Int) -> Unit = {},
    private val onSessionRevoked: () -> Unit = {},
    /** Terminal `410 vault_deleted`: engine stops itself, controller updates state. */
    private val onVaultDeleted: () -> Unit = {}
) {
    private val dao = db.syncDao()
    private val subkeys = E2eeEngine.deriveSubkeys(vaultKey)
    private val contentKey = subkeys.contentKey
    private val pathKey = subkeys.pathKey
    private val pathMacKey = subkeys.pathMacKey

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    // Activity accounting for the notification (see onActivityChanged).
    // Every unit of queued or running work holds one token from the
    // moment it is requested (not merely while it holds syncMutex),
    // so a pull/scan waiting behind a large upload still reads as
    // "syncing", and the count only reaches 0 when nothing is left.
    private val activeWorkCount = AtomicInteger(0)

    private inner class ActivityToken {
        private val released = AtomicBoolean(false)
        fun release() {
            if (!released.compareAndSet(false, true)) return
            val count = activeWorkCount.updateAndGet { (it - 1).coerceAtLeast(0) }
            onActivityChanged(count)
        }
    }

    private fun beginSyncWork(): ActivityToken {
        onActivityChanged(activeWorkCount.incrementAndGet())
        return ActivityToken()
    }

    private suspend fun <T> withSyncWork(block: suspend () -> T): T {
        val token = beginSyncWork()
        try {
            return block()
        } finally {
            token.release()
        }
    }
    private val uploadSemaphore = Semaphore(4)
    private val downloadSemaphore = Semaphore(4)
    private val suppressedPaths = ConcurrentHashMap<String, Long>()
    private var watcher: FolderWatcher? = null
    private var wsClient: WsClient? = null
    private val tmpDir = File(rootDir, ".sync-tmp")

    // Pull/commit coordination (all mutated only while syncMutex is held):
    // pullDepth > 0 while a pullChangesInternal loop is on the stack;
    // deferPullDepth > 0 during a batch (startup scan / watcher batch) whose
    // commits share one pull at the end instead of pulling per commit.
    private var pullDepth = 0
    // fullResyncDepth > 0 while a full resync is on the stack. The
    // stored cursor stays expired/ahead until a snapshot resync
    // completes (so a crash re-triggers it), which means a nested
    // pull from conflict resolution during apply would otherwise
    // recurse into another full resync; pullChangesInternal defers
    // the resync trigger instead while this is > 0.
    private var fullResyncDepth = 0
    private var deferPullDepth = 0
    private var deferredPullCursor: Long? = null

    // Conflated pull requests (WS cursor_advanced + periodic fallback):
    // at most one pull runs and at most one more is queued behind it.
    private val pullRequests = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var wsHealthy = false

    // Single-use lifecycle (P2): start() may be called once; a second
    // start() while running is a no-op instead of leaking a second
    // watcher/WS/pull-consumer set, and start() after stop() fails
    // loudly because stop() cancels the scope and wipes the subkeys.
    // Callers (AppController) already create a fresh engine per open.
    // A start() that bails on a missing/unreadable root resets to NEW
    // so it can be retried once the folder is back.
    private enum class Lifecycle { NEW, RUNNING, STOPPED }
    private val lifecycleLock = Any()
    @Volatile
    private var lifecycle = Lifecycle.NEW

    // Pull-priority flag for the single global syncMutex (P2): a queued
    // pull (WS/periodic) sets this; whoever holds the mutex for a batch
    // of local files services the pull between files instead of making
    // it wait for the whole batch/scan. A single large upload/download
    // still runs to completion under the mutex (see servicePendingPull).
    @Volatile
    private var pullPending = false

    // Activity tokens for the conflated pull queue: one token while a
    // pull is queued, one while it runs. A request landing mid-pull
    // adds the queued token, so the count never dips to 0 between the
    // running pull finishing and the queued one starting.
    private val pullActivityLock = Any()
    private var pullQueued = false
    private var pullRunning = false
    private var pullQueuedToken: ActivityToken? = null
    private var pullRunningToken: ActivityToken? = null

    // Startup race guard: the watcher starts before the initial
    // pull+scan and buffers events; they are drained afterwards so a
    // change made during startup is neither lost nor processed against
    // a half-initialised state.
    @Volatile
    private var initialSyncDone = false
    private val startupBuffer = linkedSetOf<String>()

    // Poison-change bookkeeping: transient failures retry across pulls
    // up to MAX_CHANGE_ATTEMPTS, then the change is skipped (cursor
    // advances past it) and recorded here + via onEvent so the skip is
    // visible instead of silently wedging every later change. Keyed by
    // "cursor:fileId": snapshot resync applies synthetic changes that
    // all share cursor 0 (see applySnapshotResync), so the cursor alone
    // would merge every snapshot file's failure budget into one.
    private val changeFailureCounts = ConcurrentHashMap<String, Int>()
    internal val skippedChanges: MutableList<String> =
        Collections.synchronizedList(mutableListOf())

    // Terminal / backoff state (protocol §1.4):
    // - vaultDeleted: 410 vault_deleted is final; the engine stops and
    //   never retries this vault (local files are left untouched).
    // - sessionRevokedNotified: REST session_revoked is forwarded to
    //   the controller once (ApiClient also clears tokens + notifies).
    // - uploadPausedUntilMs / apiPausedUntilMs: 413 quota_exceeded
    //   pauses uploads (pulls/deletes continue), 429 rate_limited
    //   pauses all API work for Retry-After. A one-shot resume scan is
    //   scheduled so paused uploads retry without waiting for the next
    //   watcher event.
    @Volatile
    private var vaultDeleted = false
    private val sessionRevokedNotified = java.util.concurrent.atomic.AtomicBoolean(false)
    private val vaultDeletedNotified = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var uploadPausedUntilMs = 0L
    @Volatile
    private var apiPausedUntilMs = 0L
    private val resumeScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    /** True once the server reported this vault deleted (terminal). */
    internal val isVaultDeleted: Boolean get() = vaultDeleted

    private fun uploadsPaused(): Boolean =
        nowMillis() < maxOf(uploadPausedUntilMs, apiPausedUntilMs)

    private fun apiPaused(): Boolean = nowMillis() < apiPausedUntilMs

    /**
     * Central protocol-error bookkeeping. Returns true when the error
     * is terminal for this engine (vault deleted / session revoked) and
     * the caller must stop the current batch/pull instead of retrying.
     * 413/429 set the pause windows (and schedule a resume scan) but
     * are not terminal. Safe to call repeatedly and from any thread.
     */
    private fun noteApiError(e: Exception): Boolean {
        if (e !is ApiException) return vaultDeleted
        return when {
            e.isVaultDeleted -> {
                vaultDeleted = true
                if (vaultDeletedNotified.compareAndSet(false, true)) {
                    onEvent("vault_deleted:$vaultId")
                    try {
                        onVaultDeleted()
                    } finally {
                        // Stop watcher/WS/periodic pull and wipe subkeys.
                        // If we are inside the engine scope this cancels
                        // the current coroutine at its next suspension;
                        // callers check the return value and unwind.
                        stop()
                    }
                }
                true
            }
            e.isSessionRevoked || (e.status == 401 && e.code != "unauthorized") -> {
                if (sessionRevokedNotified.compareAndSet(false, true)) {
                    onEvent("session_revoked:$vaultId")
                    onSessionRevoked()
                }
                true
            }
            e.code == "quota_exceeded" || e.status == 413 -> {
                // Pause uploads; the 120s reservation double-count
                // window can false-positive, so retry after it. Real
                // quota exhaustion re-pauses on the next attempt
                // instead of hot-looping, and the user is prompted to
                // clean history via the event/controller state.
                val used = e.details?.usedBytes
                val quota = e.details?.quotaBytes
                uploadPausedUntilMs = maxOf(
                    uploadPausedUntilMs, nowMillis() + QUOTA_PAUSE_MS
                )
                onEvent("quota_exceeded:used=${used ?: -1}:quota=${quota ?: -1}")
                scheduleResumeScan()
                false
            }
            e.code == "rate_limited" || e.status == 429 -> {
                // Strictly honour Retry-After (details/header); fall
                // back to a minute when the server sent neither.
                val waitSeconds = e.details?.retryAfterSeconds
                    ?.coerceIn(1, MAX_RATE_LIMIT_WAIT_SECONDS)
                    ?: DEFAULT_RATE_LIMIT_WAIT_SECONDS
                apiPausedUntilMs = maxOf(
                    apiPausedUntilMs, nowMillis() + waitSeconds * 1000
                )
                onEvent("rate_limited:retry_after=$waitSeconds")
                scheduleResumeScan()
                false
            }
            else -> vaultDeleted
        }
    }

    /**
     * One-shot delayed rescan after a quota/rate-limit pause so paused
     * uploads retry on their own. Coalesced; a no-op once stopped or
     * terminal. The scan itself re-checks the pause windows.
     */
    private fun scheduleResumeScan() {
        if (vaultDeleted || lifecycle == Lifecycle.STOPPED) return
        if (!resumeScheduled.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (isActive && !vaultDeleted) {
                    val waitMs = maxOf(uploadPausedUntilMs, apiPausedUntilMs) - nowMillis()
                    if (waitMs <= 0) break
                    delay(waitMs.coerceAtMost(RESUME_POLL_MAX_MS))
                }
                if (isActive && !vaultDeleted && initialSyncDone) {
                    withSyncWork {
                        syncMutex.withLock {
                            if (!vaultDeleted && !uploadsPaused()) scanLocalInternal()
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Engine stopped while waiting out the pause.
            } finally {
                resumeScheduled.set(false)
            }
        }
    }

    /**
     * Sentinel proving this root directory is the folder previously synced for
     * this vault. Lives under .rsync-state/ (already skipped by scan/watcher).
     * Written only after a scan whose result looks plausible (see
     * scanLocalGuarded); a missing sentinel plus an empty root while the DB
     * tracks many files means "wrong/unmounted/wiped folder", not "user
     * deleted everything", so delete propagation is aborted.
     */
    private val sentinelFile: File
        get() = File(
            File(rootDir, ".rsync-state"),
            "vault-" + vaultId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".sentinel"
        )

    suspend fun start() {
        // Already running: no new work, do not flash "syncing".
        if (lifecycle == Lifecycle.RUNNING) {
            startInternal()
            return
        }
        withSyncWork { startInternal() }
    }

    private suspend fun startInternal() {
        synchronized(lifecycleLock) {
            when (lifecycle) {
                Lifecycle.RUNNING -> {
                    onEvent("already_started:$vaultName")
                    return
                }
                Lifecycle.STOPPED -> throw IllegalStateException(
                    "SyncEngine for vault $vaultId was stopped and cannot be restarted; " +
                        "create a new SyncEngine"
                )
                Lifecycle.NEW -> lifecycle = Lifecycle.RUNNING
            }
        }
        E2eeEngine.ensureInitialized()
        // Never recreate a missing root when the DB already tracks files:
        // an unmounted drive / moved folder would otherwise reappear as an
        // empty directory and the startup scan would propagate a mass delete.
        // (Callers that pre-create the directory are still covered by the
        // sentinel + bulk-delete guards in scanLocalGuarded.)
        val trackedActive = dao.stateSummariesForVault(vaultId).count { !it.isDeleted }
        if (!rootDir.isDirectory) {
            if (trackedActive > 0) {
                onEvent("root_missing:${rootDir.path}:tracked=$trackedActive")
                resetLifecycleForRetry()
                return
            }
            rootDir.mkdirs()
        }
        if (!rootDir.isDirectory || !rootDir.canRead()) {
            onEvent("root_unreadable:${rootDir.path}:tracked=$trackedActive")
            resetLifecycleForRetry()
            return
        }
        tmpDir.mkdirs()
        // Watcher first (buffering), then initial pull+scan, then drain.
        watcher = FolderWatcher(rootDir) { paths -> handleLocalPaths(paths) }.also { it.start() }
        startPullConsumer()
        syncMutex.withLock {
            try {
                pullChangesInternal(forceFileId = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed initial pull (offline, transient 5xx, one
                // poison change still in its retry budget) must not
                // prevent the watcher/WS/periodic pull from starting;
                // they retry and converge. Terminal errors
                // (vault_deleted / session_revoked) are the exception:
                // noteApiError stops the engine / notifies the
                // controller, and the scan below is skipped.
                if (!noteApiError(e)) onEvent("pull_failed:${e.message}")
            }
            if (!vaultDeleted) scanLocalInternal()
        }
        if (vaultDeleted) return
        initialSyncDone = true
        val buffered = synchronized(startupBuffer) {
            val copy = startupBuffer.toSet()
            startupBuffer.clear()
            copy
        }
        if (buffered.isNotEmpty()) {
            handleLocalPaths(buffered)
        }
        wsClient = WsClient(
            api = api,
            vaultId = vaultId,
            lastCursor = { dao.cursorFor(vaultId)?.lastCursor ?: 0L },
            onCursorAdvanced = { requestPull() },
            onSessionRevoked = onSessionRevoked,
            onVaultDeleted = {
                noteApiError(ApiException(410, "vault_deleted", "vault deleted"))
            },
            onStatus = { status ->
                wsHealthy = status == "synced"
                onEvent("ws:$status")
            }
        ).also { it.start(scope) }
        startPeriodicPull()
        onEvent("started:$vaultName")
    }

    private fun resetLifecycleForRetry() {
        synchronized(lifecycleLock) {
            if (lifecycle == Lifecycle.RUNNING) lifecycle = Lifecycle.NEW
        }
    }

    /** Idempotent; terminal (see lifecycle note). Safe before start(). */
    fun stop() {
        synchronized(lifecycleLock) {
            if (lifecycle == Lifecycle.STOPPED) return
            lifecycle = Lifecycle.STOPPED
        }
        watcher?.stop()
        watcher = null
        wsClient?.stop()
        wsClient = null
        scope.cancel()
        // Queued work will never run now; do not leave the
        // notification pinned to "syncing" by orphaned tokens.
        // Late token releases are clamped at 0 and this engine is
        // terminal, so they cannot eat a successor's count (the
        // controller also identity-checks activity callbacks).
        synchronized(pullActivityLock) {
            pullQueued = false
            pullRunning = false
        }
        if (activeWorkCount.getAndSet(0) != 0) onActivityChanged(0)
        // Derived subkeys must not outlive the engine. In-flight work is
        // being cancelled anyway; wiping now makes lock/logout effective
        // even if a stray coroutine still holds a reference.
        subkeys.wipe()
    }

    private fun startPullConsumer() {
        scope.launch {
            for (ignored in pullRequests) {
                // Queued -> running: the activity token transfers, so
                // the count does not dip between queue and execution.
                synchronized(pullActivityLock) {
                    pullQueued = false
                    pullRunning = true
                    pullRunningToken = pullQueuedToken
                    pullQueuedToken = null
                }
                try {
                    if (vaultDeleted) break
                    // Rate-limit pause: wait out Retry-After before pulling
                    // again instead of hammering a throttled server. The
                    // conflated channel keeps at most one queued pull.
                    while (apiPaused() && !vaultDeleted) {
                        delay((apiPausedUntilMs - nowMillis()).coerceIn(1, RESUME_POLL_MAX_MS))
                    }
                    if (vaultDeleted) break
                    syncMutex.withLock {
                        try {
                            pullChangesInternal(forceFileId = null)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (!noteApiError(e)) onEvent("pull_failed:${e.message}")
                        }
                    }
                } finally {
                    val token = synchronized(pullActivityLock) {
                        pullRunning = false
                        val running = pullRunningToken
                        pullRunningToken = null
                        running
                    }
                    token?.release()
                }
            }
        }
    }

    /** Non-blocking, conflated: bursts collapse into one queued pull. */
    private fun requestPull() {
        synchronized(pullActivityLock) {
            if (!pullQueued) {
                pullQueued = true
                pullQueuedToken = beginSyncWork()
            }
        }
        pullPending = true
        pullRequests.trySend(Unit)
    }

    /**
     * User/service-triggered immediate sync ("sync now" button, FGS
     * notification action): queue a pull and run a guarded local scan
     * asynchronously under the same mutex as every other batch, so it
     * serializes with watcher/pull work instead of racing it. The scan
     * is the startup scan (scanLocalInternal -> scanLocalGuarded), so
     * the mass-delete guards apply exactly as at startup. No-op before
     * start / after stop / once the vault is terminally deleted; a
     * scan requested during the initial pull+scan is dropped because
     * that startup pass already covers it.
     */
    /**
     * Pull remote changes now and wait until they are applied.
     *
     * Needed after this device itself mutates server state outside the
     * engine (recycle-bin restore): the server broadcasts
     * `cursor_advanced` excluding the originating device_id, so no WS
     * push ever arrives for our own restore, and the periodic fallback
     * only runs every 5 minutes while WS looks healthy. Without an
     * explicit pull the restored file would not reappear locally for
     * minutes. Returns false when the pull could not run (engine not
     * running / vault deleted / rate-limit pause — the queued pull
     * consumer still retries in the pause case).
     */
    suspend fun pullNow(): Boolean {
        if (lifecycle != Lifecycle.RUNNING || vaultDeleted) return false
        if (apiPaused()) {
            requestPull()
            return false
        }
        return withSyncWork {
            var ok = true
            syncMutex.withLock {
                if (vaultDeleted || lifecycle != Lifecycle.RUNNING) {
                    ok = false
                } else {
                    try {
                        pullChangesInternal(forceFileId = null)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!noteApiError(e)) onEvent("pull_failed:${e.message}")
                        ok = false
                    }
                }
            }
            ok
        }
    }

    /**
     * Forces a full snapshot reconciliation against the server, clearing
     * in-memory poison-change retry/skip bookkeeping so any previously
     * skipped remote changes are re-evaluated against the authoritative
     * server snapshot, followed by a local scan.
     */
    suspend fun forceFullResync(): Boolean {
        if (lifecycle != Lifecycle.RUNNING || vaultDeleted) return false
        if (apiPaused()) {
            onEvent("full_resync_deferred:rate_limited")
            return false
        }
        return withSyncWork {
            var ok = true
            syncMutex.withLock {
                if (vaultDeleted || lifecycle != Lifecycle.RUNNING) {
                    ok = false
                } else {
                    try {
                        changeFailureCounts.clear()
                        skippedChanges.clear()
                        fullResync(forceFileId = null, reason = "manual")
                        scanLocalInternal()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!noteApiError(e)) onEvent("full_resync_failed:${e.message}")
                        ok = false
                    }
                }
            }
            ok
        }
    }

    fun syncNow() {
        if (lifecycle != Lifecycle.RUNNING || vaultDeleted) return
        // Hold activity from the request itself, not from when the
        // scan eventually wins the mutex: between the tap and the
        // scan finishing the notification must read "syncing", even
        // if the last engine event is still `ws:synced`.
        val token = beginSyncWork()
        onEvent("sync_now:$vaultName")
        requestPull()
        if (!initialSyncDone) {
            // Startup pass (already counted) covers the scan.
            token.release()
            return
        }
        val job = scope.launch {
            try {
                syncMutex.withLock {
                    if (!vaultDeleted && lifecycle == Lifecycle.RUNNING) {
                        try {
                            scanLocalInternal()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (!noteApiError(e)) onEvent("scan_failed:${e.message}")
                        }
                    }
                }
            } finally {
                token.release()
            }
        }
        // If the scope is cancelled before the job ever runs, its
        // finally may not execute; completion still releases.
        job.invokeOnCompletion { token.release() }
    }

    /**
     * Services a queued pull from inside a mutex-holding batch (local
     * watcher batch / startup scan), between files. This is the
     * conservative alternative to per-fileId locks: the global mutex
     * also serialises pullAfterCommit cursor handling, conflict
     * resolution (which pulls re-entrantly via pullDepth) and the
     * deferPullDepth batching, so splitting it per file risks cursor
     * skips and interleaved conflict handling for a latency win.
     * Trade-off: pull latency is bounded by one file's upload/download
     * instead of a whole batch, but a single very large file still
     * blocks pull until it finishes. The conflated pull consumer also
     * remains queued on the mutex and will run a (then no-op) pull
     * after the batch; correctness does not depend on which runs.
     */
    private suspend fun servicePendingPull() {
        if (!pullPending || pullDepth > 0 || vaultDeleted || apiPaused()) return
        try {
            pullChangesInternal(forceFileId = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!noteApiError(e)) onEvent("pull_failed:${e.message}")
        }
    }

    /**
     * Periodic pull fallback in case the WS channel is silently dead
     * (half-open socket, missed cursor_advanced). Every 60s while WS is
     * unhealthy, every 5 minutes while it reports synced.
     */
    private fun startPeriodicPull() {
        scope.launch {
            var tick = 0L
            while (isActive) {
                delay(PERIODIC_PULL_INTERVAL_MS)
                tick++
                if (wsHealthy && tick % PERIODIC_PULL_WS_HEALTHY_EVERY != 0L) continue
                requestPull()
            }
        }
    }

    /**
     * Suppresses watcher echo for a path we are about to write/delete
     * ourselves. On expiry the path is re-checked against recorded
     * state instead of blindly dropping whatever happened during the
     * window: a genuine user edit inside the 500ms window (mtime/size
     * no longer matching state) is processed, while our own write
     * (matching state) is a no-op.
     */
    private fun suppress(path: String) {
        val until = nowMillis() + SUPPRESS_MS
        suppressedPaths[path] = until
        scope.launch {
            delay(SUPPRESS_MS + 50)
            if (suppressedPaths[path] != until) return@launch // superseded; that one re-checks
            suppressedPaths.remove(path)
            try {
                recheckSuppressedPath(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onEvent("suppress_recheck_failed:$path:${e.message}")
            }
        }
    }

    private suspend fun recheckSuppressedPath(path: String) {
        if (!initialSyncDone) {
            // Startup drain will process it; buffer rather than race the scan.
            synchronized(startupBuffer) { startupBuffer.add(path) }
            return
        }
        val state = dao.stateForPath(vaultId, path)
        val file = fileFor(path)
        val needsProcessing = if (file.isFile) {
            state == null || state.isDeleted ||
                file.lastModified() != state.localMtimeMs ||
                file.length() != state.localSizeBytes
        } else {
            state != null && !state.isDeleted
        }
        if (needsProcessing) handleLocalPaths(setOf(path))
    }

    private fun isSuppressed(path: String): Boolean {
        val until = suppressedPaths[path] ?: return false
        return until > nowMillis()
    }

    private fun fileFor(normalizedPath: String): File =
        File(rootDir, normalizedPath.replace('/', File.separatorChar))

    private fun relativePath(file: File): String =
        file.relativeTo(rootDir).path.replace('\\', '/')

    private fun skipInternal(path: String): Boolean =
        SyncPathFilter.isIgnoredRelativePath(path)

    private fun normalizeOrNull(raw: String): String? = try {
        E2eeEngine.normalizePath(raw)
    } catch (_: Exception) {
        null
    }

    /**
     * Symlink policy (P2): symlinks are never synced. A symlinked file
     * is not uploaded (its target may live outside the vault), a
     * symlinked directory is not descended into, and remote content is
     * never written through a symlinked ancestor (that would escape
     * the root). The vault root itself may be a symlink; only
     * components below it are checked. A remote file landing exactly
     * on a symlink path replaces the link itself via atomic move
     * (target untouched) and materialises as a regular file.
     */
    private fun isSymlink(file: File): Boolean =
        Files.isSymbolicLink(file.toPath())

    private fun hasSymlinkAncestor(normalizedPath: String): Boolean {
        val segments = normalizedPath.split('/')
        var current = rootDir
        for (segment in segments.dropLast(1)) {
            current = File(current, segment)
            if (isSymlink(current)) return true
        }
        return false
    }

    /**
     * Canonicalises an on-disk NFD name to the NFC form paths are
     * stored/synced in (normalizePath NFC-normalises). Without this,
     * on a normalization-sensitive filesystem (Linux) the NFC lookup
     * misses the NFD file and it silently never syncs. Renames only
     * when the NFC target does not already exist; if both spellings
     * exist that is a collision and the caller must skip the file.
     * Returns true when [normalizedPath] now names the file/dir.
     */
    private fun canonicalizeOnDisk(rawPath: String, normalizedPath: String): Boolean {
        if (rawPath == normalizedPath) return true
        val rawFile = fileFor(rawPath)
        val target = fileFor(normalizedPath)
        if (!rawFile.exists()) return false
        if (target.exists()) {
            onEvent("path_collision:$rawPath vs $normalizedPath")
            return false
        }
        target.parentFile?.mkdirs()
        suppress(normalizedPath)
        val moved = try {
            Files.move(rawFile.toPath(), target.toPath())
            true
        } catch (_: Exception) {
            rawFile.renameTo(target)
        }
        if (moved) onEvent("path_normalized:$rawPath -> $normalizedPath")
        return moved
    }

    /**
     * A directory was deleted or moved out of the root: the watcher
     * only reports the directory path itself, so enumerate the known
     * tracked files under it and emit a file-level delete for each.
     * (Directory rename within the root arrives as delete-old +
     * create-new; [tryDirectoryRenames] runs first and maps the files
     * it can firmly attribute, so only the unmapped remainder under
     * the old prefix is deleted here.)
     */
    private suspend fun deleteStatesUnderDirectory(dirPath: String) {
        val prefix = "$dirPath/"
        val victims = dao.stateSummariesForVault(vaultId)
            .filter { !it.isDeleted && it.path.startsWith(prefix) }
        for (victim in victims) {
            if (vaultDeleted || apiPaused()) return
            servicePendingPull()
            // A pull serviced above may have recreated this file.
            if (fileFor(victim.path).isFile) continue
            try {
                handleLocalDeleteInternal(victim.path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) return
                onEvent("delete_failed:${victim.path}:${e.message}")
            }
        }
    }

    private class DirectoryRenameOutcome(
        val mappedOldPaths: Set<String>,
        val mappedNewPaths: Set<String>
    )

    /**
     * Directory-rename detection + application, shared by the watcher
     * batch path and the startup scan. [disappeared] are tracked files
     * missing on disk; [appearedPaths] are untracked files present on
     * disk. Pairs inferred by [detectDirectoryRenames] are committed
     * as renames (same fileId, new path); everything else is left for
     * the caller's normal delete/upload processing, so a failed or
     * unconfident mapping degrades to the old delete + create.
     *
     * The protocol has no dedicated rename op: an upsert mutation with
     * the same file_id and base_revision, a fresh encrypted_path /
     * path_hash for the new path, and the previous version's
     * encrypted_meta / chunks / ciphertext_bytes is exactly a rename
     * (the server only rejects a path_hash owned by another *active*
     * file). No blobs are re-uploaded for unchanged content. Remote
     * devices apply it through the existing P0 move semantics in
     * applyRemoteChange (oldPath removal, dirty-file conflict copy).
     */
    private suspend fun tryDirectoryRenames(
        disappeared: List<DisappearedFile>,
        appearedPaths: Collection<String>
    ): DirectoryRenameOutcome {
        val empty = DirectoryRenameOutcome(emptySet(), emptySet())
        val gone = disappeared
            .filter { !fileFor(it.path).isFile }
            .distinctBy { it.path }
        if (gone.isEmpty()) return empty
        // Only hash appeared files that could anchor or counterpart a
        // disappeared file: exact matches share size (and basename),
        // content-changed counterparts share the relative path, hence
        // the basename. Everything else is an unrelated new file.
        val goneSizes = gone.map { it.sizeBytes }.toSet()
        val goneNames = gone.map { it.path.substringAfterLast('/') }.toSet()
        val appeared = mutableListOf<AppearedFile>()
        for (path in appearedPaths.distinct()) {
            val file = fileFor(path)
            if (!file.isFile || isSymlink(file) || hasSymlinkAncestor(path)) continue
            if (file.length() !in goneSizes &&
                path.substringAfterLast('/') !in goneNames
            ) {
                continue
            }
            // Re-check untracked: a pull serviced since discovery may
            // have claimed this path for a remote file.
            if (dao.stateForPath(vaultId, path) != null) continue
            val hash = try {
                sha256HexStreaming(file)
            } catch (_: Exception) {
                continue // unreadable: cannot anchor, upload path reports it
            }
            appeared.add(AppearedFile(path, hash, file.length()))
        }
        val pairs = detectDirectoryRenames(gone, appeared)
        if (pairs.isEmpty()) return empty

        val mappedOld = mutableSetOf<String>()
        val mappedNew = mutableSetOf<String>()
        for (pair in pairs.sortedBy { it.oldPath }) {
            servicePendingPull()
            // Re-validate against current state: the pull above (or an
            // earlier pair) may have moved/recreated either side.
            val state = dao.stateFor(pair.fileId)
            if (state == null || state.isDeleted || state.path != pair.oldPath) continue
            if (!fileFor(pair.newPath).isFile) continue
            if (dao.stateForPath(vaultId, pair.newPath) != null) continue
            val caseVariant = dao.caseVariantStates(vaultId, pair.newPath)
                .firstOrNull { !it.isDeleted && it.fileId != pair.fileId }
            if (caseVariant != null) {
                onEvent("rename_skipped_case_collision:${pair.oldPath} -> ${pair.newPath}")
                continue
            }
            if (!commitRename(state, pair.newPath, invalidateLocalSnapshot = pair.contentChanged)) {
                continue // fallback: caller deletes old + uploads new
            }
            mappedOld.add(pair.oldPath)
            mappedNew.add(pair.newPath)
            if (pair.contentChanged) {
                // Rename landed; now upload the edited content as a
                // normal upsert of the same fileId at the new path.
                // If this fails the state already points at the new
                // path with a stale hash, so the next scan/watcher
                // pass retries the upload instead of recreating.
                try {
                    handleLocalUpsertInternal(pair.newPath, forceReencrypt = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onEvent("rename_upload_failed:${pair.newPath}:${e.message}")
                }
            }
        }
        for ((prefixes, group) in pairs
            .filter { it.oldPath in mappedOld }
            .groupBy { it.oldPrefix to it.newPrefix }
        ) {
            onEvent(
                "directory_renamed:${prefixes.first} -> ${prefixes.second}:files=${group.size}"
            )
        }
        return DirectoryRenameOutcome(mappedOld, mappedNew)
    }

    /**
     * Commits a pure rename of [state] to [newPath]: same fileId,
     * chunks and meta, fresh encrypted path. The recorded local
     * mtime/size snapshot is kept as-is (a rename preserves both, and
     * keeping the old values lets the next upsert check notice a touch
     * and refresh it); [invalidateLocalSnapshot] zeroes the mtime so a
     * following content upload cannot take the unchanged fast path
     * when the edited file happens to share size and mtime.
     * Returns false on any commit failure, leaving state untouched so
     * the caller falls back to delete + create. That includes
     * stale_revision (concurrent remote change: the fallback delete
     * pulls and keeps the remote version, the new side uploads as a
     * new file — data preserved, fileId not) and path_conflict
     * (another active file owns the target path server-side).
     */
    private suspend fun commitRename(
        state: LocalSyncState,
        newPath: String,
        invalidateLocalSnapshot: Boolean
    ): Boolean {
        val chunks = decodeChunks(state.chunksJson)
        if (state.encryptedMeta.isEmpty() ||
            (state.localSizeBytes > 0 && chunks.isEmpty())
        ) {
            // Incomplete local metadata (should not happen for states
            // written by upload/download): renaming would publish a
            // version remote devices cannot decrypt/verify.
            onEvent("rename_skipped_incomplete_state:${state.path} -> $newPath")
            return false
        }
        val encryptedPath = E2eeEngine.encryptPath(pathKey, vaultId, state.fileId, newPath)
        val refs = chunks.toMutableList()
        var response: com.rsync.shared.protocol.CommitResponse? = null
        var repairs = 0
        while (response == null) {
            val mutation = CommitMutation(
                op = "upsert",
                fileId = state.fileId,
                baseRevision = state.revision,
                encryptedPath = encryptedPath,
                pathHash = E2eeEngine.pathHash(pathMacKey, newPath),
                encryptedMeta = state.encryptedMeta,
                ciphertextBytes = state.ciphertextBytes,
                chunks = refs.map { it.cipherHash }
            )
            try {
                response = api.commit(vaultId, CommitRequest(deviceId, listOf(mutation)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                // A referenced blob can have been GC'd since the last
                // version: re-upload exactly details.missing from the
                // local file (plain hashes verified per chunk) and
                // retry the rename instead of degrading to delete+create.
                val missing = e.details?.missingBlobs?.toSet().orEmpty()
                val localFile = fileFor(newPath)
                val repaired = e.code == "missing_blobs" && missing.isNotEmpty() &&
                    repairs < MAX_MISSING_BLOB_REPAIRS && localFile.isFile &&
                    try {
                        repairMissingBlobs(localFile, state.fileId, refs, missing, newPath)
                    } catch (repairError: CancellationException) {
                        throw repairError
                    } catch (_: Exception) {
                        false
                    }
                if (repaired) {
                    repairs++
                    continue
                }
                noteApiError(e)
                onEvent("rename_failed:${state.path} -> $newPath:${e.message}")
                return false
            } catch (e: Exception) {
                onEvent("rename_failed:${state.path} -> $newPath:${e.message}")
                return false
            }
        }
        val commitResponse = response ?: return false
        val result = commitResponse.results.firstOrNull() ?: return false
        dao.upsertStateDedup(
            state.copy(
                path = newPath,
                revision = result.revision,
                versionId = result.versionId,
                encryptedPath = encryptedPath,
                chunksJson = encodeChunks(refs),
                localMtimeMs = if (invalidateLocalSnapshot) 0L else state.localMtimeMs,
                updatedAt = nowMillis()
            )
        )
        onEvent("renamed:${state.path} -> $newPath")
        pullAfterCommit(commitResponse.cursor)
        return true
    }

    // -----------------------------------------------------------------------
    // Hashing / streaming helpers
    // -----------------------------------------------------------------------

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun sha256HexStreaming(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Streams [file] in CHUNK_SIZE blocks. Only one plaintext chunk is
     * materialised at a time by the producer; consumers that launch
     * async work per chunk must apply their own backpressure (the
     * upload path acquires a semaphore permit before launching).
     */
    private suspend fun streamChunks(file: File, action: suspend (Int, ByteArray) -> Unit) {
        FileInputStream(file).buffered().use { input ->
            var index = 0
            while (true) {
                val buffer = ByteArray(E2eeEngine.CHUNK_SIZE)
                var read = 0
                while (read < buffer.size) {
                    val n = input.read(buffer, read, buffer.size - read)
                    if (n < 0) break
                    read += n
                }
                if (read == 0) break
                action(index++, if (read == buffer.size) buffer else buffer.copyOf(read))
                if (read < buffer.size) break
            }
        }
    }

    private fun copyFileStreaming(source: File, dest: File) {
        dest.parentFile?.mkdirs()
        FileInputStream(source).buffered().use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
                output.channel.force(true)
            }
        }
    }

    /** Best-effort fsync of a directory so a rename into it is durable. */
    private fun fsyncDir(dir: File?) {
        if (dir == null) return
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Some platforms/filesystems refuse directory fsync; the
            // file itself was already forced before the rename.
        }
    }

    /** Copies [source] to a private temp snapshot (conflict preservation). */
    private fun snapshotLocalFile(source: File): File {
        tmpDir.mkdirs()
        val snapshot = File(tmpDir, "snap-${newFileId()}")
        copyFileStreaming(source, snapshot)
        return snapshot
    }

    // -----------------------------------------------------------------------
    // Public event entry points
    // -----------------------------------------------------------------------

    private suspend fun handleLocalPaths(paths: Set<String>) {
        if (vaultDeleted) return
        if (!initialSyncDone) {
            // Covered by the startup activity token.
            synchronized(startupBuffer) { startupBuffer.addAll(paths) }
            return
        }
        withSyncWork { handleLocalPathsInternal(paths) }
    }

    private suspend fun handleLocalPathsInternal(paths: Set<String>) {
        syncMutex.withLock {
            E2eeEngine.ensureInitialized()
            deferPullDepth++
            try {
                // Directory rename within the root arrives as delete-old
                // + create-new in (usually) one debounced batch. Detect
                // and commit it as renames first, preserving fileIds;
                // the per-path loop below then no-ops on the mapped new
                // paths (tracked, unchanged) and deletes/uploads only
                // the unmapped remainder. A detection failure must not
                // block the batch: it degrades to delete + create.
                try {
                    detectRenamesInBatch(paths)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (noteApiError(e)) return@withLock
                    onEvent("rename_detect_failed:${e.message}")
                }
                for (raw in paths) {
                    if (vaultDeleted) break
                    servicePendingPull()
                    if (vaultDeleted) break
                    val path = normalizeOrNull(raw) ?: continue
                    if (skipInternal(path)) continue
                    if (isSuppressed(path)) continue // expiry re-check covers real edits
                    val rawFile = fileFor(raw.replace('\\', '/'))
                    if (isSymlink(rawFile) || isSymlink(fileFor(path))) {
                        onEvent("symlink_skipped:$path")
                        continue
                    }
                    // NFD on-disk spelling -> canonical NFC before lookup.
                    if (rawFile.exists() && !canonicalizeOnDisk(raw.replace('\\', '/'), path)) {
                        continue
                    }
                    val target = fileFor(path)
                    when {
                        target.isFile -> {
                            if (uploadsPaused()) {
                                // Quota/rate-limit pause: leave the file
                                // for the scheduled resume scan instead
                                // of failing every watcher batch.
                                onEvent("upload_paused:$path")
                                continue
                            }
                            try {
                                handleLocalUpsertInternal(path, forceReencrypt = false)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (noteApiError(e)) break
                                onEvent("upload_failed:$path:${e.message}")
                            }
                        }
                        target.isDirectory -> {
                            // Directory appeared (created / renamed in):
                            // upload the files under it that rename
                            // detection did not already map. Empty
                            // directories are NOT synced (no directory
                            // objects in the protocol); they neither
                            // upload nor materialise on other devices.
                            uploadDirectoryContents(path)
                        }
                        else -> {
                            // File deleted, or a whole directory deleted /
                            // moved out of the root (only the directory
                            // path is reported): delete the tracked file
                            // at this path plus every tracked file under it.
                            // Deletes still run during a quota pause
                            // (they free space); a rate-limit pause
                            // defers them to the resume scan.
                            if (apiPaused()) {
                                onEvent("delete_paused:$path")
                                continue
                            }
                            try {
                                handleLocalDeleteInternal(path)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (noteApiError(e)) break
                                onEvent("delete_failed:$path:${e.message}")
                            }
                            if (!vaultDeleted) deleteStatesUnderDirectory(path)
                        }
                    }
                }
            } finally {
                deferPullDepth--
                if (deferPullDepth == 0) flushDeferredPullAfterCommit()
            }
        }
    }

    /**
     * Gathers rename evidence for one watcher batch and applies any
     * directory renames it firmly supports. Runs only when the batch
     * hints at one (an untracked file, a new directory, or a missing
     * tracked path), so plain edits of tracked files pay nothing.
     *
     * Evidence is deliberately wider than the batch itself, because a
     * rename's two sides can land in different batches: on the create
     * side the old files are already missing from disk, and on the
     * delete side the new files are already present but unreported, so
     * a delete hint triggers a walk for untracked files. Suppressed
     * paths (our own remote-apply writes/deletes) never count as
     * evidence, so a remote rename echo cannot re-map anything.
     */
    private suspend fun detectRenamesInBatch(rawPaths: Set<String>) {
        val batchFiles = mutableListOf<String>()
        val batchDirs = mutableListOf<String>()
        val missingPaths = mutableListOf<String>()
        for (raw in rawPaths) {
            val path = normalizeOrNull(raw) ?: continue
            if (skipInternal(path) || isSuppressed(path)) continue
            val rawFile = fileFor(raw.replace('\\', '/'))
            if (isSymlink(rawFile) || isSymlink(fileFor(path))) continue
            if (rawFile.exists() && !canonicalizeOnDisk(raw.replace('\\', '/'), path)) {
                continue
            }
            val target = fileFor(path)
            when {
                target.isFile -> batchFiles.add(path)
                target.isDirectory -> batchDirs.add(path)
                else -> missingPaths.add(path)
            }
        }
        if (batchFiles.isEmpty() && batchDirs.isEmpty() && missingPaths.isEmpty()) return
        val summaries = dao.stateSummariesForVault(vaultId)
        val statePaths = summaries.map { it.path }.toSet()
        val active = summaries.filter { !it.isDeleted }
        val untrackedBatchFiles = batchFiles.filter { it !in statePaths }
        val hasDeleteHint = missingPaths.any { missing ->
            active.any { it.path == missing || it.path.startsWith("$missing/") }
        }
        if (untrackedBatchFiles.isEmpty() && batchDirs.isEmpty() && !hasDeleteHint) return
        val disappeared = active
            .filter { !fileFor(it.path).isFile }
            .map { DisappearedFile(it.path, it.fileId, it.wholePlainSha256, it.localSizeBytes) }
        if (disappeared.isEmpty()) return
        val appearedPaths = linkedSetOf<String>()
        appearedPaths.addAll(untrackedBatchFiles)
        for (dir in batchDirs) {
            appearedPaths.addAll(collectUntrackedFiles(fileFor(dir), statePaths))
        }
        if (hasDeleteHint) {
            // The create side may not have been reported yet (split
            // batch): look for the renamed files anywhere in the tree.
            appearedPaths.addAll(collectUntrackedFiles(rootDir, statePaths))
        }
        if (appearedPaths.isEmpty()) return
        tryDirectoryRenames(disappeared, appearedPaths)
    }

    /**
     * Untracked regular files under [dir] (normalized paths, symlinks
     * and internal dirs skipped, NFD spellings canonicalised like the
     * upload path does).
     */
    private fun collectUntrackedFiles(dir: File, statePaths: Set<String>): List<String> {
        if (!dir.isDirectory) return emptyList()
        val files = mutableListOf<String>()
        dir.walkTopDown()
            .onEnter { it == dir || !isSymlink(it) }
            .forEach { file ->
                if (file.isFile && !isSymlink(file)) {
                    val rel = relativePath(file)
                    if (!skipInternal(rel)) {
                        normalizeOrNull(rel)?.let { normalized ->
                            if (normalized !in statePaths && !isSuppressed(normalized) &&
                                canonicalizeOnDisk(rel, normalized)
                            ) {
                                files.add(normalized)
                            }
                        }
                    }
                }
            }
        return files
    }

    /** Uploads every regular file under a newly appeared directory. */
    private suspend fun uploadDirectoryContents(dirPath: String) {
        val dir = fileFor(dirPath)
        val files = mutableListOf<String>()
        dir.walkTopDown()
            .onEnter { it == dir || !isSymlink(it) }
            .forEach { file ->
                if (file.isFile && !isSymlink(file)) {
                    val rel = relativePath(file)
                    if (!skipInternal(rel)) {
                        normalizeOrNull(rel)?.let { normalized ->
                            if (canonicalizeOnDisk(rel, normalized)) files.add(normalized)
                        }
                    }
                }
            }
        for (path in files) {
            if (vaultDeleted || uploadsPaused()) return
            servicePendingPull()
            if (isSuppressed(path)) continue
            try {
                handleLocalUpsertInternal(path, forceReencrypt = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) return
                onEvent("upload_failed:$path:${e.message}")
            }
        }
    }

    // -----------------------------------------------------------------------
    // Local scanning and upload
    // -----------------------------------------------------------------------

    private suspend fun scanLocalInternal() {
        deferPullDepth++
        try {
            scanLocalGuarded()
        } finally {
            deferPullDepth--
            if (deferPullDepth == 0) flushDeferredPullAfterCommit()
        }
    }

    /**
     * Startup scan with mass-delete protection. Delete propagation (tracked
     * file missing on disk -> commit delete) is aborted for this scan, while
     * uploads of present files still proceed, when any of these hold:
     *  - the directory walk reported errors (unreadable subtree): missing
     *    files may simply be invisible, not deleted;
     *  - the sentinel exists but names a different vault (wrong folder);
     *  - no sentinel, an empty root, and >10 tracked files: the classic
     *    unmounted/wiped/wrong-folder case. Stock users upgrading (no
     *    sentinel yet) with a non-empty, plausible scan get the sentinel
     *    written below and sync normally; an empty root with <=10 tracked
     *    files is treated as a legitimate delete-all / first sync;
     *  - pending deletes exceed max(10, tracked/2): a bulk disappearance is
     *    far more likely to be a mount/permission accident than intent.
     *    Trade-off: a genuine bulk delete done while the app was closed
     *    will not propagate from the startup scan (event
     *    scan_delete_aborted:... is emitted); deleting while running, or in
     *    smaller batches, still propagates. The sentinel is only written
     *    after a plausible scan, so an aborted scan re-evaluates next start
     *    instead of blessing a wrong folder.
     */
    private suspend fun scanLocalGuarded() {
        if (!rootDir.isDirectory) {
            onEvent("scan_delete_aborted:root_missing:${rootDir.path}")
            return
        }
        // normalized path -> actual on-disk relative path (differs for
        // NFD spellings). Empty directories are not synced: only files
        // are collected, and a directory with no files neither uploads
        // nor is recreated on other devices.
        val diskFiles = linkedMapOf<String, String>()
        val collidingPaths = mutableSetOf<String>()
        val walkErrors = mutableListOf<String>()
        rootDir.walkTopDown()
            .onEnter { it == rootDir || !isSymlink(it) }
            .onFail { file, e -> walkErrors.add("${file.path}:${e.message}") }
            .forEach { file ->
                if (file.isFile && !isSymlink(file)) {
                    val rel = relativePath(file)
                    if (!skipInternal(rel)) {
                        val normalized = normalizeOrNull(rel) ?: return@forEach
                        val previous = diskFiles.put(normalized, rel)
                        if (previous != null && previous != rel) {
                            // Two on-disk spellings (e.g. NFC + NFD) map
                            // to one synced path: sync neither.
                            collidingPaths.add(normalized)
                            onEvent("path_collision:$previous vs $rel")
                        }
                    }
                }
            }
        // Case-only collisions (Foo.txt vs foo.txt): distinct here, but
        // the same file on case-insensitive filesystems. Upload neither
        // side; picking a winner would corrupt the other device.
        val byLowerCase = diskFiles.keys.groupBy { it.lowercase() }
        for ((_, variants) in byLowerCase) {
            if (variants.size > 1) {
                collidingPaths.addAll(variants)
                onEvent("path_case_collision:${variants.joinToString(",")}")
            }
        }
        val diskPaths = diskFiles.keys
        val summaries = dao.stateSummariesForVault(vaultId)
        val activeStates = summaries.filter { !it.isDeleted }
        var pendingDeletes = activeStates.filter { it.path !in diskPaths }
        val deleteThreshold = maxOf(10, activeStates.size / 2)
        val sentinel = readSentinel()
        // Directory renamed while the app was closed: map it before
        // the bulk-delete guard counts the old paths as deletions
        // (a large renamed directory is not a mass delete) and before
        // the upload loop re-uploads the new paths as new files.
        // Skipped when the walk was incomplete or the folder is
        // provably wrong: missing files may be invisible rather than
        // renamed, and a wrong folder must not inherit fileIds. The
        // hash-exact anchor requirement is what makes this safe even
        // without a sentinel yet (stock upgrade): a different folder
        // would need identical relative paths and contents.
        var mappedNewPaths = emptySet<String>()
        if (walkErrors.isEmpty() && (sentinel == null || sentinel == vaultId) &&
            pendingDeletes.isNotEmpty()
        ) {
            val statePaths = summaries.map { it.path }.toSet()
            val appearedPaths = diskPaths.filter { path ->
                path !in statePaths && path !in collidingPaths &&
                    canonicalizeOnDisk(diskFiles.getValue(path), path)
            }
            if (appearedPaths.isNotEmpty()) {
                try {
                    val outcome = tryDirectoryRenames(
                        pendingDeletes.map {
                            DisappearedFile(it.path, it.fileId, it.wholePlainSha256, it.localSizeBytes)
                        },
                        appearedPaths
                    )
                    mappedNewPaths = outcome.mappedNewPaths
                    if (outcome.mappedOldPaths.isNotEmpty()) {
                        pendingDeletes = pendingDeletes
                            .filter { it.path !in outcome.mappedOldPaths }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onEvent("rename_detect_failed:${e.message}")
                }
            }
        }
        var abortReason: String? = when {
            walkErrors.isNotEmpty() ->
                "walk_error:${walkErrors.first()}:errors=${walkErrors.size}"
            sentinel != null && sentinel != vaultId ->
                "sentinel_mismatch"
            sentinel == null && diskPaths.isEmpty() && activeStates.size > 10 ->
                "empty_root_without_sentinel:tracked=${activeStates.size}"
            pendingDeletes.size > deleteThreshold ->
                "bulk_delete:pending=${pendingDeletes.size}:tracked=${activeStates.size}:threshold=$deleteThreshold"
            else -> null
        }
        if (abortReason == null && sentinel == null && !writeSentinel()) {
            // Cannot prove this folder on the next start; do not propagate
            // deletes from a scan we cannot bless.
            abortReason = "sentinel_write_failed"
        }
        if (abortReason != null) {
            onEvent("scan_delete_aborted:$abortReason")
        }
        // Unchanged files take the mtime/size fast path in
        // handleLocalUpsertInternal and are not hashed at all.
        for ((path, actualRel) in diskFiles) {
            if (vaultDeleted) return
            if (path in collidingPaths) continue
            if (path in mappedNewPaths) continue // rename already committed
            if (uploadsPaused()) {
                // Leave the rest for the resume scan; deletes below
                // still run unless rate-limited.
                onEvent("upload_paused:$path")
                break
            }
            servicePendingPull()
            if (!canonicalizeOnDisk(actualRel, path)) continue
            try {
                handleLocalUpsertInternal(path, forceReencrypt = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) return
                onEvent("upload_failed:$path:${e.message}")
            }
        }
        if (abortReason != null) return
        for (state in pendingDeletes) {
            if (vaultDeleted || apiPaused()) return
            servicePendingPull()
            // A pull serviced above may have recreated this file.
            if (fileFor(state.path).isFile) continue
            try {
                handleLocalDeleteInternal(state.path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) return
                onEvent("delete_failed:${state.path}:${e.message}")
            }
        }
    }

    /** Returns the vaultId recorded in the sentinel, or null if absent/unreadable-as-absent. */
    private fun readSentinel(): String? {
        val file = sentinelFile
        if (!file.isFile) return null
        return try {
            file.readText().trim().ifEmpty { "" }
        } catch (_: Exception) {
            ""
        }
    }

    private fun writeSentinel(): Boolean = try {
        sentinelFile.parentFile?.mkdirs()
        sentinelFile.writeText(vaultId + "\n")
        sentinelFile.isFile
    } catch (_: Exception) {
        false
    }

    /**
     * True when the file on disk holds content that was never synced for
     * [state]. Fast path: mtime+size identical to the recorded snapshot
     * means clean without hashing (same blind spot as every mtime-based
     * watcher: a same-size edit that also restores mtime is missed until
     * something else touches the file). Otherwise the whole-file hash
     * is compared by streaming; an unreadable file counts as dirty so it
     * is preserved, not deleted.
     */
    private fun isLocalDirty(state: LocalSyncState, file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        if (file.lastModified() == state.localMtimeMs && file.length() == state.localSizeBytes) {
            return false
        }
        if (state.wholePlainSha256.isNotEmpty()) {
            return try {
                sha256HexStreaming(file) != state.wholePlainSha256
            } catch (_: Exception) {
                true
            }
        }
        return true // mtime/size already differ and no hash to compare
    }

    /** Saves [content] as a conflict copy next to [normalizedPath] and uploads it as a new file. */
    private suspend fun saveConflictCopy(normalizedPath: String, content: ByteArray): String {
        val conflictPath = uniqueConflictPath(normalizedPath)
        writeAtomic(conflictPath, fileFor(conflictPath), content)
        try {
            handleLocalUpsertInternal(conflictPath, forceReencrypt = false)
        } catch (e: Exception) {
            // The copy stays on disk; the next scan/watcher pass uploads it.
            onEvent("conflict_upload_failed:$conflictPath:${e.message}")
        }
        onEvent("conflict:$normalizedPath -> $conflictPath")
        return conflictPath
    }

    /** Streaming variant of [saveConflictCopy] for large local snapshots. */
    private suspend fun saveConflictCopyFromFile(normalizedPath: String, source: File): String {
        val conflictPath = uniqueConflictPath(normalizedPath)
        val dest = fileFor(conflictPath)
        suppress(conflictPath)
        copyFileStreaming(source, dest)
        try {
            handleLocalUpsertInternal(conflictPath, forceReencrypt = false)
        } catch (e: Exception) {
            onEvent("conflict_upload_failed:$conflictPath:${e.message}")
        }
        onEvent("conflict:$normalizedPath -> $conflictPath")
        return conflictPath
    }

    /**
     * Streaming two-pass upload.
     *
     * Pass 1 streams the file once computing the whole-file hash and
     * per-chunk plaintext hashes, deciding per chunk whether the
     * previous version's ciphertext can be reused (same index + same
     * plaintext hash; the AAD binds the index). The server is then
     * asked which reused blobs it is missing. Pass 2 streams the file
     * again, encrypting and uploading only chunks that are new or
     * missing, with at most 4 wires in flight; chunk hashes are
     * re-verified so a file modified mid-upload aborts instead of
     * committing a mix of two versions (already-uploaded blobs become
     * harmless orphans for server GC).
     */
    /**
     * Uploads one blob with bounded in-place retries for the two
     * transient protocol conflicts: 409 `conflict` (blob is being GC
     * claimed; protocol says retry shortly) and 429 with a short
     * `Retry-After` (<= 10s; longer waits go through the pause
     * machinery instead of blocking the sync mutex). 413/429-long/
     * terminal errors propagate to the caller's [noteApiError].
     */
    private suspend fun uploadBlobWithRetry(hash: String, wire: ByteArray) {
        var conflictRetries = 0
        var rateLimitRetried = false
        while (true) {
            try {
                api.uploadBlob(vaultId, hash, wire)
                return
            } catch (e: ApiException) {
                when {
                    e.code == "conflict" && conflictRetries < MAX_BLOB_UPLOAD_CONFLICT_RETRIES -> {
                        conflictRetries++
                        delay(500L shl (conflictRetries - 1))
                    }
                    (e.code == "rate_limited" || e.status == 429) && !rateLimitRetried -> {
                        val waitSeconds = e.details?.retryAfterSeconds ?: throw e
                        if (waitSeconds > 10) throw e
                        rateLimitRetried = true
                        delay(waitSeconds.coerceAtLeast(1) * 1000)
                    }
                    else -> throw e
                }
            }
        }
    }

    /**
     * Re-uploads exactly the chunks the server named in
     * `details.missing` (protocol §4.2: unreferenced blobs are GC'd
     * after a 120s grace, so a slow large-file upload can lose its
     * earliest chunks before commit). The original wire bytes are not
     * retained, so each missing chunk is re-encrypted from the local
     * file (fresh nonce => new cipher hash, same index/plain hash)
     * and [refs] is updated in place; the caller then retries the
     * commit with the new hashes. Returns false when none of the
     * missing hashes belong to [refs] (nothing repairable here).
     */
    private suspend fun repairMissingBlobs(
        target: File,
        fileId: String,
        refs: MutableList<ChunkRef>,
        missing: Set<String>,
        pathForError: String
    ): Boolean {
        val indices = refs.indices.filter { refs[it].cipherHash in missing }.toSet()
        if (indices.isEmpty()) return false
        onEvent("missing_blobs_repair:$pathForError:chunks=${indices.size}")
        coroutineScope {
            val uploads = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
            streamChunks(target) { index, chunk ->
                if (index in indices) {
                    if (sha256Hex(chunk) != refs[index].plainHash) {
                        throw IllegalStateException("file changed during upload: $pathForError")
                    }
                    uploadSemaphore.acquire()
                    uploads.add(async {
                        try {
                            val encrypted = E2eeEngine.encryptChunk(
                                contentKey, vaultId, fileId, index, chunk
                            )
                            refs[index] = ChunkRef(
                                encrypted.ciphertextSha256, encrypted.plainSha256
                            )
                            uploadBlobWithRetry(encrypted.ciphertextSha256, encrypted.wire)
                        } finally {
                            uploadSemaphore.release()
                        }
                    })
                }
            }
            uploads.awaitAll()
        }
        return true
    }

    private suspend fun handleLocalUpsertInternal(path: String, forceReencrypt: Boolean) {
        val target = fileFor(path)
        if (!target.exists() || !target.isFile) return
        val normalized = normalizeOrNull(path) ?: return
        if (isSymlink(target) || hasSymlinkAncestor(normalized)) {
            onEvent("symlink_skipped:$normalized")
            return
        }
        val existingState = dao.stateForPath(vaultId, normalized)
        if (existingState == null) {
            // Refuse to introduce a path that differs from a tracked
            // one only by case: it would alias that file on
            // case-insensitive filesystems. (Checked only for new
            // paths; an exact-path tracked file is already established,
            // and the remote-apply side checks its own arrivals.)
            val variant = dao.caseVariantStates(vaultId, normalized)
                .firstOrNull { !it.isDeleted }
            if (variant != null) {
                onEvent("path_case_collision:$normalized vs ${variant.path}")
                return
            }
        }
        val fileId = existingState?.fileId ?: newFileId()
        val sizeBefore = target.length()
        val mtimeBefore = target.lastModified()

        // Fast path: unchanged since the recorded snapshot. This is what
        // makes the startup scan O(stat) instead of O(bytes) per file.
        if (existingState != null && !existingState.isDeleted &&
            existingState.path == normalized &&
            existingState.wholePlainSha256.isNotEmpty() &&
            existingState.localMtimeMs == mtimeBefore &&
            existingState.localSizeBytes == sizeBefore
        ) {
            return
        }

        // encrypted_meta cap precheck: past ~731 chunks (~1.43 GiB)
        // the server rejects every commit for this file (400), so
        // hashing/uploading its chunks first would be pure waste and
        // the failure would only surface as an opaque commit error.
        // Skip visibly instead; the file stays local and syncs if it
        // later shrinks under the cap.
        if (exceedsEncryptedMetaLimit(sizeBefore, mtimeBefore)) {
            onEvent(
                "file_too_large_for_encrypted_meta:$normalized:size_bytes=$sizeBefore" +
                    ":chunks=${chunkCountForSize(sizeBefore)}" +
                    ":encrypted_meta_chars=" +
                    encryptedMetaChars(
                        chunkCountForSize(sizeBefore), mtimeBefore, sizeBefore
                    ) +
                    ":limit=$MAX_ENCRYPTED_META_CHARS"
            )
            return
        }

        // Also reuse chunks from a soft-deleted state at the same path:
        // fileId is preserved above, and the missingBlobs check below
        // transparently re-encrypts any chunk already GC'd on the server.
        val previousChunks = if (existingState != null) {
            decodeChunks(existingState.chunksJson)
        } else {
            emptyList()
        }

        // Pass 1: plan.
        val wholeDigest = MessageDigest.getInstance("SHA-256")
        val plannedRefs = mutableListOf<ChunkRef>()
        val needsEncrypt = mutableListOf<Boolean>()
        streamChunks(target) { index, chunk ->
            wholeDigest.update(chunk)
            val chunkPlainHash = sha256Hex(chunk)
            // Cross-version dedup is only valid at the same chunk index
            // because the AAD binds chunk_index.
            val previous = if (!forceReencrypt && index < previousChunks.size &&
                previousChunks[index].plainHash == chunkPlainHash
            ) {
                previousChunks[index]
            } else {
                null
            }
            if (previous != null) {
                plannedRefs.add(previous)
                needsEncrypt.add(false)
            } else {
                plannedRefs.add(ChunkRef(cipherHash = "", plainHash = chunkPlainHash))
                needsEncrypt.add(true)
            }
        }
        val plainHash = wholeDigest.digest().joinToString("") { "%02x".format(it) }
        checkFileUnchanged(target, sizeBefore, mtimeBefore, normalized)

        if (existingState != null && !existingState.isDeleted &&
            existingState.path == normalized && existingState.wholePlainSha256 == plainHash
        ) {
            // Content identical, only touched: refresh the stat snapshot
            // so the fast path applies next time.
            if (existingState.localMtimeMs != mtimeBefore ||
                existingState.localSizeBytes != sizeBefore
            ) {
                dao.upsertStateDedup(
                    existingState.copy(localMtimeMs = mtimeBefore, localSizeBytes = sizeBefore)
                )
            }
            return
        }

        // Which reused blobs does the server still need?
        val reusedHashes = plannedRefs
            .filterIndexed { index, _ -> !needsEncrypt[index] }
            .map { it.cipherHash }
            .distinct()
        if (reusedHashes.isNotEmpty()) {
            val missing = mutableSetOf<String>()
            for (batch in reusedHashes.chunked(200)) {
                missing.addAll(api.missingBlobs(vaultId, batch))
            }
            for (index in plannedRefs.indices) {
                if (!needsEncrypt[index] && plannedRefs[index].cipherHash in missing) {
                    // Reused chunk missing on the server: re-encrypt with
                    // a fresh nonce in pass 2.
                    needsEncrypt[index] = true
                }
            }
        }

        // Pass 2: encrypt + upload only what is needed, bounded.
        val uploadStartedAtMs = nowMillis()
        val refs = arrayOfNulls<ChunkRef>(plannedRefs.size)
        for (index in plannedRefs.indices) {
            if (!needsEncrypt[index]) refs[index] = plannedRefs[index]
        }
        if (needsEncrypt.any { it }) {
            coroutineScope {
                val uploads = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                streamChunks(target) { index, chunk ->
                    val planned = plannedRefs.getOrNull(index)
                        ?: throw IllegalStateException("file grew during upload: $normalized")
                    if (sha256Hex(chunk) != planned.plainHash) {
                        throw IllegalStateException("file changed during upload: $normalized")
                    }
                    if (needsEncrypt[index]) {
                        // Backpressure: acquire before launching so at most
                        // 4 plaintext chunks + wires are held in memory.
                        uploadSemaphore.acquire()
                        uploads.add(async {
                            try {
                                val encrypted = E2eeEngine.encryptChunk(
                                    contentKey, vaultId, fileId, index, chunk
                                )
                                refs[index] = ChunkRef(
                                    encrypted.ciphertextSha256, encrypted.plainSha256
                                )
                                uploadBlobWithRetry(encrypted.ciphertextSha256, encrypted.wire)
                            } finally {
                                uploadSemaphore.release()
                            }
                        })
                    }
                }
                uploads.awaitAll()
            }
        }
        checkFileUnchanged(target, sizeBefore, mtimeBefore, normalized)
        val finalRefs = refs
            .map { it ?: throw IllegalStateException("missing chunk ref for $normalized") }
            .toMutableList()

        // Large/slow upload: chunks uploaded early may already be past
        // the server's 120s unreferenced-blob GC grace. Re-check and
        // repair missing ones *before* committing so the commit lands
        // inside the fresh grace window instead of failing first.
        if (finalRefs.isNotEmpty() &&
            nowMillis() - uploadStartedAtMs >= BLOB_GRACE_RECHECK_MS
        ) {
            val missing = mutableSetOf<String>()
            for (batch in finalRefs.map { it.cipherHash }.distinct().chunked(200)) {
                missing.addAll(api.missingBlobs(vaultId, batch))
            }
            if (missing.isNotEmpty()) {
                repairMissingBlobs(target, fileId, finalRefs, missing, normalized)
                checkFileUnchanged(target, sizeBefore, mtimeBefore, normalized)
            }
        }

        val encryptedPath = E2eeEngine.encryptPath(pathKey, vaultId, fileId, normalized)
        val pathHash = E2eeEngine.pathHash(pathMacKey, normalized)
        val meta = EncryptedMetaPlain(
            clientMtimeMs = mtimeBefore,
            plainSizeBytes = sizeBefore,
            chunkPlainHashes = finalRefs.map { it.plainHash }
        )
        val encryptedMeta = E2eeEngine.encryptMeta(pathKey, vaultId, fileId, meta)
        val ciphertextBytes = sizeBefore + CHUNK_WIRE_OVERHEAD_BYTES.toLong() * finalRefs.size
        val baseRevision = existingState?.revision ?: 0L

        // Commit, repairing missing_blobs from details.missing: only
        // the named chunks are re-uploaded (re-encrypted) and the
        // commit retried, bounded rounds because each round's repair
        // refreshes grace for the repaired chunks while others keep
        // ageing on very large files.
        var response: com.rsync.shared.protocol.CommitResponse? = null
        var repairs = 0
        while (response == null) {
            val mutation = CommitMutation(
                op = "upsert",
                fileId = fileId,
                baseRevision = baseRevision,
                encryptedPath = encryptedPath,
                pathHash = pathHash,
                encryptedMeta = encryptedMeta,
                ciphertextBytes = ciphertextBytes,
                chunks = finalRefs.map { it.cipherHash }
            )
            try {
                response = api.commit(vaultId, CommitRequest(deviceId, listOf(mutation)))
            } catch (e: ApiException) {
                when (e.code) {
                    "stale_revision" -> {
                        val snapshot = snapshotLocalFile(target)
                        try {
                            resolveStaleConflict(normalized, fileId, snapshot, existingState)
                        } finally {
                            snapshot.delete()
                        }
                        return
                    }
                    "path_conflict" -> {
                        val snapshot = snapshotLocalFile(target)
                        try {
                            resolvePathConflict(
                                normalized, snapshot,
                                conflictingFileId = e.details?.conflictingFileId,
                                expectedPathHash = pathHash,
                                reportedPathHash = e.details?.pathHash
                            )
                        } finally {
                            snapshot.delete()
                        }
                        return
                    }
                    "missing_blobs" -> {
                        val missing = e.details?.missingBlobs?.toSet().orEmpty()
                        val repaired = missing.isNotEmpty() &&
                            repairs < MAX_MISSING_BLOB_REPAIRS &&
                            repairMissingBlobs(target, fileId, finalRefs, missing, normalized)
                        if (repaired) {
                            repairs++
                            checkFileUnchanged(target, sizeBefore, mtimeBefore, normalized)
                            continue
                        }
                        if (missing.isEmpty() && !forceReencrypt) {
                            // Older server without details: fall back to
                            // the previous whole-file re-encrypt once.
                            handleLocalUpsertInternal(normalized, forceReencrypt = true)
                            return
                        }
                        noteApiError(e)
                        throw e
                    }
                    else -> {
                        // 413/429 pause bookkeeping, terminal handling;
                        // the batch caller reports the failure.
                        noteApiError(e)
                        throw e
                    }
                }
            }
        }
        val commitResponse = response
            ?: throw IllegalStateException("commit loop exited without a response for $normalized")
        val result = commitResponse.results.firstOrNull() ?: return
        val baseSnapshot = if (sizeBefore <= BASE_SNAPSHOT_MAX_BYTES) {
            val bytes = target.readBytes()
            if (ThreeWayMerge.isProbablyText(bytes)) {
                E2eeEngine.encryptBaseSnapshot(contentKey, vaultId, fileId, bytes)
            } else {
                null
            }
        } else {
            null
        }
        val newState = LocalSyncState(
            fileId = fileId,
            vaultId = vaultId,
            path = normalized,
            revision = result.revision,
            versionId = result.versionId,
            encryptedPath = encryptedPath,
            encryptedMeta = encryptedMeta,
            ciphertextBytes = ciphertextBytes,
            localMtimeMs = mtimeBefore,
            localSizeBytes = sizeBefore,
            wholePlainSha256 = plainHash,
            chunksJson = encodeChunks(finalRefs),
            isDeleted = false,
            baseContentEncrypted = baseSnapshot,
            updatedAt = nowMillis()
        )
        dao.upsertStateDedup(newState)
        onEvent("uploaded:$normalized")
        // State first (so our own echo is recognised by versionId), then pull
        // up to the commit cursor instead of jumping straight to it.
        pullAfterCommit(commitResponse.cursor)
    }

    private fun checkFileUnchanged(target: File, sizeBefore: Long, mtimeBefore: Long, path: String) {
        if (!target.isFile || target.length() != sizeBefore || target.lastModified() != mtimeBefore) {
            throw IllegalStateException("file changed during upload: $path")
        }
    }

    private suspend fun handleLocalDeleteInternal(path: String) {
        val state = dao.stateForPath(vaultId, path) ?: return
        if (state.isDeleted) return
        val response = try {
            api.commit(
                vaultId,
                CommitRequest(
                    deviceId,
                    listOf(CommitMutation(op = "delete", fileId = state.fileId, baseRevision = state.revision))
                )
            )
        } catch (e: ApiException) {
            if (e.code == "stale_revision") {
                pullChangesInternal(forceFileId = state.fileId)
                val refreshed = dao.stateFor(state.fileId)
                if (refreshed != null && !refreshed.isDeleted) {
                    // Remote updated while local deleted: keep the remote latest version.
                    onEvent("delete_conflict:$path")
                } else {
                    onEvent("deleted:$path")
                }
                return
            }
            noteApiError(e)
            throw e
        }
        val result = response.results.firstOrNull() ?: return
        dao.upsertStateDedup(
            state.copy(
                isDeleted = true,
                revision = result.revision,
                versionId = result.versionId,
                baseContentEncrypted = null,
                updatedAt = nowMillis()
            )
        )
        onEvent("deleted:$path")
        pullAfterCommit(response.cursor)
    }

    // -----------------------------------------------------------------------
    // Conflict resolution
    // -----------------------------------------------------------------------

    /**
     * [localSnapshot] is a temp copy of the local content taken before
     * the pull below can overwrite the file; it is owned by the caller.
     */
    private suspend fun resolveStaleConflict(
        normalizedPath: String,
        fileId: String,
        localSnapshot: File,
        oldState: LocalSyncState?
    ) {
        val base = oldState?.baseContentEncrypted?.let {
            try {
                E2eeEngine.decryptBaseSnapshot(contentKey, vaultId, fileId, it)
            } catch (_: Exception) {
                null
            }
        }
        pullChangesInternal(forceFileId = fileId)
        val refreshed = dao.stateFor(fileId)
        if (refreshed == null || refreshed.isDeleted) {
            // Remote deleted the file while it was modified locally; local edit wins via upsert.
            writeAtomicFromFile(normalizedPath, fileFor(normalizedPath), localSnapshot, moveSource = false)
            handleLocalUpsertInternal(normalizedPath, forceReencrypt = false)
            return
        }
        // The remote version may live at a renamed path; merge/resurrect
        // there instead of recreating the old path.
        val effectivePath = refreshed.path
        val target = fileFor(effectivePath)
        if (!target.exists()) {
            writeAtomicFromFile(effectivePath, target, localSnapshot, moveSource = false)
            handleLocalUpsertInternal(effectivePath, forceReencrypt = false)
            return
        }
        if (sha256HexStreaming(localSnapshot) == sha256HexStreaming(target)) return
        if (localSnapshot.length() <= MERGE_MAX_BYTES && target.length() <= MERGE_MAX_BYTES) {
            resolveConflictContent(
                effectivePath, fileId, localSnapshot.readBytes(), target.readBytes(), base
            )
        } else {
            saveConflictCopyFromFile(effectivePath, localSnapshot)
        }
    }

    /**
     * Commit-side `path_conflict`: another active file owns this path
     * server-side. [conflictingFileId]/[reportedPathHash] come from the
     * error details when present: the pull below must materialise that
     * file at the original path before our content is re-uploaded as a
     * conflict copy, and a reported path_hash that does not match ours
     * is surfaced (server inconsistency) without changing the safe
     * conflict-copy outcome. (Restore-side path_conflict is handled by
     * the restore caller with override path fields; see ApiClient.)
     */
    private suspend fun resolvePathConflict(
        normalizedPath: String,
        localSnapshot: File,
        conflictingFileId: String? = null,
        expectedPathHash: String? = null,
        reportedPathHash: String? = null
    ) {
        if (reportedPathHash != null && expectedPathHash != null &&
            reportedPathHash != expectedPathHash
        ) {
            onEvent("path_conflict_hash_mismatch:$normalizedPath")
        }
        val conflictPath = uniqueConflictPath(normalizedPath)
        val conflictFile = fileFor(conflictPath)
        suppress(conflictPath)
        copyFileStreaming(localSnapshot, conflictFile)
        // Remove the local file at the original path so the remote file can be pulled cleanly.
        val original = fileFor(normalizedPath)
        if (original.exists()) original.delete()
        pullChangesInternal(forceFileId = conflictingFileId)
        if (conflictingFileId != null && dao.stateFor(conflictingFileId) == null) {
            // The conflicting file did not arrive via pull (already
            // past our cursor, or deleted since): the conflict copy
            // still preserves local content; the original path will
            // converge on the next pull/scan.
            onEvent("path_conflict_unseen:$normalizedPath:$conflictingFileId")
        }
        handleLocalUpsertInternal(conflictPath, forceReencrypt = false)
        onEvent("conflict:$normalizedPath -> $conflictPath")
    }

    private suspend fun resolveConflictContent(
        normalizedPath: String,
        fileId: String,
        localContent: ByteArray,
        remoteContent: ByteArray,
        base: ByteArray?
    ) {
        if (localContent.contentEquals(remoteContent)) return
        // Strict UTF-8 on all three sides: GBK/Latin-1 content must go
        // to a conflict copy byte-for-byte, never through a lenient
        // decode that would replace invalid sequences with U+FFFD.
        val baseText = base?.let { ThreeWayMerge.decodeUtf8Strict(it) }
        val localText = ThreeWayMerge.decodeUtf8Strict(localContent)
        val remoteText = ThreeWayMerge.decodeUtf8Strict(remoteContent)
        val merged = if (baseText != null && localText != null && remoteText != null &&
            localContent.size <= MERGE_MAX_BYTES && remoteContent.size <= MERGE_MAX_BYTES
        ) {
            ThreeWayMerge.merge(baseText, localText, remoteText)
        } else {
            null
        }
        if (merged != null) {
            val target = fileFor(normalizedPath)
            writeAtomic(normalizedPath, target, merged.encodeToByteArray())
            onEvent("merged:$normalizedPath")
            handleLocalUpsertInternal(normalizedPath, forceReencrypt = false)
            return
        }
        saveConflictCopy(normalizedPath, localContent)
    }

    private suspend fun uniqueConflictPath(normalizedPath: String): String {
        val dir = normalizedPath.substringBeforeLast('/', "")
        val name = normalizedPath.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now())
        val baseName = "$stem.conflict-$deviceId-$ts$ext"
        var candidate = if (dir.isEmpty()) baseName else "$dir/$baseName"
        var counter = 2
        // Also avoid paths already tracked in the DB (including
        // tombstones) whose file is currently absent: reusing one
        // would silently take over that fileId's path slot.
        while (fileFor(candidate).exists() || dao.stateForPath(vaultId, candidate) != null ||
            dao.caseVariantStates(vaultId, candidate).any { !it.isDeleted }
        ) {
            val suffix = "-$counter"
            val altName = if (dot > 0) {
                "$stem.conflict-$deviceId-$ts$suffix$ext"
            } else {
                "$baseName-$counter"
            }
            candidate = if (dir.isEmpty()) altName else "$dir/$altName"
            counter++
        }
        return candidate
    }

    // -----------------------------------------------------------------------
    // Remote pull / apply
    // -----------------------------------------------------------------------

    private suspend fun pullChangesInternal(forceFileId: String?) {
        pullChangesInternal(forceFileId, allowResync = true)
    }

    private suspend fun pullChangesInternal(forceFileId: String?, allowResync: Boolean) {
        if (vaultDeleted) return
        pullPending = false
        pullDepth++
        try {
            var cursor = dao.cursorFor(vaultId)?.lastCursor ?: 0L
            var safety = 0
            while (safety++ < 1000) {
                val response = try {
                    api.changes(vaultId, cursor, 100)
                } catch (e: ApiException) {
                    // 410 cursor_expired: the stored cursor fell behind
                    // the 180-day changelog retention window. Retrying
                    // the same cursor would fail forever; the protocol
                    // answer is a full resync from cursor 0.
                    if (e.code == "cursor_expired" && fullResyncDepth > 0) {
                        // Nested pull (conflict resolution) during a
                        // resync whose stored cursor is still expired:
                        // defer to the resync already on the stack
                        // instead of recursing into another one. The
                        // caller proceeds against local state, which
                        // preserves its content as merge/conflict copy.
                        onEvent(
                            "pull_resync_deferred_during_full_resync:" +
                                "cursor_expired:cursor=$cursor"
                        )
                        return
                    }
                    if (allowResync && e.code == "cursor_expired") {
                        fullResync(forceFileId, "cursor_expired:cursor=$cursor")
                        return
                    }
                    throw e
                }
                if (response.latestCursor < cursor) {
                    // Cursor ahead of the server (vault rebuilt / server
                    // restored to an earlier point): incremental pull
                    // can never converge from here. Full resync.
                    if (fullResyncDepth > 0) {
                        onEvent(
                            "pull_resync_deferred_during_full_resync:" +
                                "cursor_ahead:cursor=$cursor" +
                                ":latest=${response.latestCursor}"
                        )
                        return
                    }
                    if (allowResync) {
                        fullResync(
                            forceFileId,
                            "cursor_ahead:cursor=$cursor:latest=${response.latestCursor}"
                        )
                        return
                    }
                    onEvent(
                        "pull_cursor_ahead_unresolved:cursor=$cursor" +
                            ":latest=${response.latestCursor}"
                    )
                    break
                }
                if (response.changes.isEmpty()) {
                    if (response.hasMore) {
                        // Inconsistent page: advancing to latestCursor
                        // would skip whatever hasMore claims exists.
                        // Stop here; the next pull retries from cursor.
                        onEvent(
                            "pull_empty_page_has_more:cursor=$cursor:latest=${response.latestCursor}"
                        )
                    } else if (response.latestCursor > cursor) {
                        cursor = response.latestCursor
                        advanceCursorMonotonic(cursor)
                    }
                    break
                }
                val pageStartCursor = cursor
                for (change in response.changes) {
                    applyWithPoisonPolicy(change) {
                        applyRemoteChange(change, forceFileId)
                    }
                    // Monotonic: a nested pull (conflict resolution) may
                    // already have advanced the stored cursor further; never
                    // move it backwards over applied changes.
                    cursor = maxOf(cursor, change.cursor)
                    advanceCursorMonotonic(cursor)
                }
                if (!response.hasMore) {
                    if (response.latestCursor > cursor) {
                        cursor = response.latestCursor
                        advanceCursorMonotonic(cursor)
                    }
                    break
                }
                if (cursor <= pageStartCursor) {
                    // Server claims more pages but made no progress;
                    // avoid a hot loop.
                    onEvent("pull_no_progress:cursor=$cursor:latest=${response.latestCursor}")
                    break
                }
            }
        } finally {
            pullDepth--
        }
    }

    /**
     * Applies one change under the poison-change policy: transient
     * failures retry across pulls up to MAX_CHANGE_ATTEMPTS (cursor
     * stays behind the change meanwhile, by rethrowing); after that —
     * or immediately for non-transient failures — the change is
     * isolated, recorded and skipped so later changes are not blocked
     * forever by one bad row (corrupt blob, undecryptable meta,
     * integrity failure). State for the file is left as it was, and a
     * later change for the same file still applies normally.
     */
    private suspend fun applyWithPoisonPolicy(
        change: ChangeItem,
        apply: suspend () -> Unit
    ) {
        val failureKey = "${change.cursor}:${change.fileId}"
        try {
            apply()
            changeFailureCounts.remove(failureKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Terminal (vault_deleted/session_revoked) and pause (429)
            // bookkeeping first: never count these as poison changes.
            if (noteApiError(e)) throw e
            if (e is ApiException && (e.code == "rate_limited" || e.status == 429)) throw e
            val attempts = changeFailureCounts.merge(failureKey, 1, Int::plus) ?: 1
            if (isTransient(e) && attempts < MAX_CHANGE_ATTEMPTS) {
                onEvent(
                    "apply_failed_retry:cursor=${change.cursor}:fileId=${change.fileId}" +
                        ":attempt=$attempts:${e.message}"
                )
                throw e
            }
            changeFailureCounts.remove(failureKey)
            val record = "cursor=${change.cursor}:fileId=${change.fileId}" +
                ":attempts=$attempts:${e.message}"
            skippedChanges.add(record)
            onEvent("change_skipped:$record")
        }
    }

    /**
     * Full resync after cursor_expired / cursor-ahead. Prefers the
     * snapshot endpoint (protocol §4.6): it lists every currently
     * active file, so absence is authoritative and long-unchanged
     * files outside the changelog retention window are still seen.
     * Only a 404/405 from the snapshot route (an older server without
     * the endpoint; terminal codes such as vault_deleted /
     * session_revoked never degrade) falls back to replaying the
     * retained changelog in [fullResyncReplay]. Any other snapshot
     * failure — network, 5xx, or a page sequence that fails validation
     * in [collectSnapshot] — aborts the resync with the stored cursor
     * untouched, so the next pull re-enters resync instead of acting
     * on a partial snapshot.
     */
    private suspend fun fullResync(forceFileId: String?, reason: String) {
        fullResyncDepth++
        try {
            fullResyncInternal(forceFileId, reason)
        } finally {
            fullResyncDepth--
        }
    }

    private suspend fun fullResyncInternal(forceFileId: String?, reason: String) {
        onEvent("full_resync_started:$reason")
        val collected = try {
            collectSnapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if ((e.status == 404 || e.status == 405) &&
                e.code != "vault_deleted" && e.code != "session_revoked"
            ) {
                onEvent(
                    "full_resync_snapshot_unavailable:status=${e.status}:code=${e.code}"
                )
                null
            } else {
                noteApiError(e)
                onEvent(
                    "full_resync_snapshot_failed:status=${e.status}:code=${e.code}"
                )
                throw e
            }
        } catch (e: Exception) {
            onEvent("full_resync_snapshot_failed:${e.message}")
            throw e
        }
        if (collected == null) {
            fullResyncReplay(forceFileId)
            return
        }
        applySnapshotResync(forceFileId, collected.first, collected.second)
    }

    /**
     * Collects the complete snapshot (protocol §4.6) before anything
     * is applied or deleted: a partial snapshot must never act as
     * authoritative absence. Pages are keyed by file_id in dictionary
     * order; the sequence is validated strictly — file_ids strictly
     * increasing across page boundaries (which also rejects
     * duplicates), `next_after_file_id` present exactly when
     * `has_more` and equal to the page's last file_id, no empty page
     * claiming `has_more`, page size within the requested limit, and
     * `snapshot_cursor` never regressing. Any violation throws and
     * the caller aborts without touching local state or the cursor.
     * Returns the first page's snapshot_cursor (the catch-up point
     * for /changes, per §4.6) with every collected file.
     */
    private suspend fun collectSnapshot(): Pair<Long, List<SnapshotFileItem>> {
        val files = mutableListOf<SnapshotFileItem>()
        val seen = mutableSetOf<String>()
        var afterFileId: String? = null
        var snapshotCursor: Long? = null
        var pages = 0
        while (true) {
            if (++pages > SNAPSHOT_MAX_PAGES) {
                throw IllegalStateException(
                    "snapshot pagination exceeded $SNAPSHOT_MAX_PAGES pages"
                )
            }
            val page = api.snapshot(vaultId, afterFileId, SNAPSHOT_PAGE_LIMIT)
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
            if (page.files.size > SNAPSHOT_PAGE_LIMIT) {
                throw IllegalStateException(
                    "snapshot page size ${page.files.size} exceeds limit " +
                        SNAPSHOT_PAGE_LIMIT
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
            ?: throw IllegalStateException("snapshot produced no pages")
        onEvent(
            "full_resync_snapshot_collected:files=${files.size}" +
                ":snapshot_cursor=$cursor:pages=$pages"
        )
        return cursor to files
    }

    /**
     * Applies a fully collected snapshot. Each file goes through the
     * same [applyResyncChange] conflict preservation as changelog
     * replay (dirty local content merges / conflict-copies, a clean
     * ahead/divergent local version is preserved before the snapshot
     * version takes the path), as a synthetic upsert with cursor 0:
     * the stored cursor must not move while applying, because it is
     * either expired or ahead of the server and therefore re-triggers
     * a full resync on the next pull if this one crashes or fails
     * partway. (A synthetic cursor of snapshot_cursor would advance
     * the stored cursor on the first applied file and strand the
     * rest.) Only after every file and the absence reconciliation
     * complete is the cursor set — directly via upsertCursor, since
     * the cursor-ahead case must move it backwards — to the first
     * page's snapshot_cursor, then /changes catches up whatever
     * landed during pagination. The catch-up pull runs with
     * allowResync=false: this resync is already on the stack (inside
     * the outer pull, pullDepth > 0), and a still-expired/ahead
     * catch-up must surface to the next ordinary pull rather than
     * recurse into another resync here.
     */
    private suspend fun applySnapshotResync(
        forceFileId: String?,
        snapshotCursor: Long,
        items: List<SnapshotFileItem>
    ) {
        // Absence may only judge files tracked before this resync:
        // conflict copies / case-collision states created while
        // applying are not in the snapshot but must never be deleted
        // as "absent".
        val preExistingIds = dao.stateSummariesForVault(vaultId)
            .map { it.fileId }.toSet()
        val snapshotIds = items.map { it.fileId }.toSet()
        for (item in items) {
            val change = ChangeItem(
                cursor = 0L,
                op = "upsert",
                fileId = item.fileId,
                versionId = item.versionId,
                revision = item.revision,
                encryptedPath = item.encryptedPath,
                pathHash = item.pathHash,
                encryptedMeta = item.encryptedMeta,
                ciphertextBytes = item.ciphertextBytes,
                chunks = item.chunks,
                deletedAt = null,
                updatedAt = item.updatedAt
            )
            applyWithPoisonPolicy(change) {
                applyResyncChange(change, forceFileId)
            }
        }
        val (absentDeleted, absentDirtyPreserved) =
            reconcileAbsentAfterSnapshot(
                preExistingIds, snapshotIds, forceFileId,
                snapshotEmpty = items.isEmpty()
            )
        dao.upsertCursor(VaultCursor(vaultId, snapshotCursor, nowMillis()))
        onEvent(
            "full_resync_snapshot_applied:files=${items.size}" +
                ":absent_deleted=$absentDeleted" +
                ":absent_dirty_preserved=$absentDirtyPreserved" +
                ":snapshot_cursor=$snapshotCursor"
        )
        pullChangesInternal(forceFileId, allowResync = false)
        onEvent(
            "full_resync_snapshot_completed:files=${items.size}" +
                ":snapshot_cursor=$snapshotCursor"
        )
    }

    /**
     * Reconciles pre-existing tracked files absent from a complete
     * snapshot. Absence is authoritative here (unlike changelog
     * replay): the file was deleted remotely or never existed on
     * this server fork. A clean file is deleted locally and its
     * state row kept as a tombstone — revision and encrypted fields
     * retained so the path slot stays claimed and a later stale
     * upsert is recognised, but versionId cleared so the same
     * version reappearing in a future snapshot (server restored
     * back) is applied instead of early-returning as already-applied
     * over a missing file. A dirty file's content is never deleted
     * outright: it is first saved (and uploaded) as a conflict copy
     * under a new fileId, mirroring the remote-delete path in
     * [applyRemoteChange], and only then is the original removed
     * and tombstoned. Keeping it in place instead would wedge: its
     * next upload commits against a base_revision the server has
     * moved past (remote delete) or never had (fork), and the
     * stale-conflict pull cannot re-deliver a delete already behind
     * the snapshot cursor. The forced file is the exception: the
     * stale-conflict caller holds its own snapshot and decides, so
     * it is kept untouched. Existing tombstones and untracked local
     * files are never touched.
     *
     * Mass-delete guard: an empty snapshot while more than
     * [SNAPSHOT_EMPTY_ABSENT_GUARD_THRESHOLD] tracked files are
     * absent is far more likely a wrong/rebuilt-empty server than a
     * genuine delete-all, so the whole absence phase is skipped
     * (snapshot files still apply and the cursor still advances;
     * kept clean files are not re-uploaded, so nothing resurrects
     * server-side). Trade-off, as with the scan bulk-delete guard: a
     * genuine delete-all of many files while this device was away
     * past cursor expiry leaves the local copies in place until the
     * user deletes them locally.
     *
     * Returns (clean deleted, dirty preserved) counts. A per-file
     * failure is reported and that file kept; it does not abort the
     * resync or block the cursor.
     */
    private suspend fun reconcileAbsentAfterSnapshot(
        preExistingIds: Set<String>,
        snapshotIds: Set<String>,
        forceFileId: String?,
        snapshotEmpty: Boolean
    ): Pair<Int, Int> {
        val candidates = dao.stateSummariesForVault(vaultId).filter {
            !it.isDeleted && it.fileId in preExistingIds && it.fileId !in snapshotIds
        }
        if (candidates.isEmpty()) return 0 to 0
        if (snapshotEmpty &&
            candidates.size > SNAPSHOT_EMPTY_ABSENT_GUARD_THRESHOLD
        ) {
            onEvent(
                "full_resync_snapshot_mass_delete_guard:absent=${candidates.size}" +
                    ":threshold=$SNAPSHOT_EMPTY_ABSENT_GUARD_THRESHOLD" +
                    ":kept=${candidates.size}"
            )
            return 0 to 0
        }
        var deleted = 0
        var dirtyPreserved = 0
        for (summary in candidates) {
            // Re-read: applying the snapshot may have taken over this
            // path (dedup removes the row) or tombstoned the file.
            val state = dao.stateFor(summary.fileId) ?: continue
            if (state.isDeleted) continue
            try {
                val file = fileFor(state.path)
                when {
                    state.fileId == forceFileId ->
                        onEvent(
                            "full_resync_snapshot_absent_force_kept:${state.path}"
                        )
                    file.exists() && !file.isFile ->
                        // Directory/symlink at the tracked path is not
                        // ours to remove; leave state and content for
                        // scan/watcher to sort out.
                        onEvent(
                            "full_resync_snapshot_absent_nonregular_kept:${state.path}"
                        )
                    isLocalDirty(state, file) -> {
                        val snapshot = snapshotLocalFile(file)
                        val conflictPath = try {
                            saveConflictCopyFromFile(state.path, snapshot)
                        } finally {
                            snapshot.delete()
                        }
                        suppress(state.path)
                        file.delete()
                        if (file.exists()) {
                            throw IllegalStateException(
                                "could not delete absent dirty file ${state.path}"
                            )
                        }
                        tombstoneAbsentAfterSnapshot(state)
                        dirtyPreserved++
                        onEvent(
                            "full_resync_snapshot_absent_dirty_preserved:" +
                                "${state.path} -> $conflictPath"
                        )
                    }
                    else -> {
                        if (file.isFile) {
                            suppress(state.path)
                            file.delete()
                            if (file.exists()) {
                                throw IllegalStateException(
                                    "could not delete absent clean file ${state.path}"
                                )
                            }
                        }
                        tombstoneAbsentAfterSnapshot(state)
                        deleted++
                        onEvent(
                            "full_resync_snapshot_absent_deleted:${state.path}"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (noteApiError(e)) throw e
                onEvent(
                    "full_resync_snapshot_absent_failed:${state.path}:${e.message}"
                )
            }
        }
        return deleted to dirtyPreserved
    }

    /** Tombstone for a snapshot-absent file; see [reconcileAbsentAfterSnapshot]. */
    private suspend fun tombstoneAbsentAfterSnapshot(state: LocalSyncState) {
        dao.upsertState(
            state.copy(
                isDeleted = true,
                versionId = "",
                baseContentEncrypted = null,
                localMtimeMs = 0,
                localSizeBytes = 0,
                updatedAt = nowMillis()
            )
        )
    }

    /**
     * Changelog-replay full resync, for servers without the snapshot
     * endpoint: replay the retained changelog from cursor 0 and
     * reconcile against local state, instead of wedging on a cursor
     * the server can no longer serve incrementally.
     *
     * Only the latest change per fileId is applied (in cursor order):
     * replaying every intermediate version would downgrade clean files
     * through history and manufacture spurious conflicts. Local
     * unsynced edits are preserved through the normal conflict paths
     * in [applyRemoteChange] (merge / conflict copy); a clean local
     * version that is ahead of (or divergent from) the remote latest —
     * the fork case — is likewise preserved as a conflict copy before
     * the remote latest takes the path (see [applyResyncChange]).
     *
     * Tracked files absent from the replay are kept, never deleted:
     * absence does not prove remote deletion, because a file created
     * before the retention window and unchanged since has no retained
     * changelog row at all, and without a snapshot there is no way to
     * distinguish that from a long-ago delete. Keeping them risks a
     * stale local copy surviving a remote delete, but deleting them
     * would destroy the only local copy of a live file. Dirty absent
     * files stay dirty and upload via scan/watcher, hitting the
     * stale-revision conflict flow if the remote moved.
     *
     * The stored cursor is reset to 0 only after the full changelog
     * has been collected, then advanced as each latest change applies,
     * so a crash mid-resync resumes incrementally (or re-enters resync
     * if still expired) instead of losing track. If even cursor 0 is
     * expired (retention pruned past it and the server does not exempt
     * 0), the failure is surfaced once per pull via event + throw
     * rather than looping.
     */
    private suspend fun fullResyncReplay(forceFileId: String?) {
        val latestByFile = linkedMapOf<String, ChangeItem>()
        var cursor = 0L
        var latestCursor = 0L
        var safety = 0
        while (safety++ < 10_000) {
            val response = try {
                api.changes(vaultId, cursor, 100)
            } catch (e: ApiException) {
                if (e.code == "cursor_expired") {
                    onEvent("full_resync_failed:cursor_expired_at:$cursor")
                }
                throw e
            }
            latestCursor = maxOf(latestCursor, response.latestCursor)
            if (response.changes.isEmpty()) {
                if (response.hasMore) {
                    onEvent(
                        "full_resync_failed:empty_page_has_more:cursor=$cursor" +
                            ":latest=${response.latestCursor}"
                    )
                    throw IllegalStateException(
                        "full resync: empty page with has_more at cursor $cursor"
                    )
                }
                break
            }
            val pageStartCursor = cursor
            for (change in response.changes) {
                val previous = latestByFile[change.fileId]
                if (previous == null || change.cursor >= previous.cursor) {
                    latestByFile[change.fileId] = change
                }
                cursor = maxOf(cursor, change.cursor)
            }
            if (!response.hasMore) break
            if (cursor <= pageStartCursor) {
                onEvent("full_resync_failed:no_progress:cursor=$cursor")
                throw IllegalStateException("full resync: no progress at cursor $cursor")
            }
        }
        // Collection succeeded: now reset the stored cursor and replay.
        dao.upsertCursor(VaultCursor(vaultId, 0L, nowMillis()))
        changeFailureCounts.clear()
        val ordered = latestByFile.values.sortedBy { it.cursor }
        for (change in ordered) {
            applyWithPoisonPolicy(change) {
                applyResyncChange(change, forceFileId)
            }
            advanceCursorMonotonic(change.cursor)
        }
        if (latestCursor > 0L) advanceCursorMonotonic(latestCursor)
        reconcileAbsentAfterResync(latestByFile.keys)
        onEvent(
            "full_resync_completed:files=${ordered.size}:latest_cursor=$latestCursor"
        )
    }

    /**
     * Applies the remote latest change for one file during a full
     * resync, preserving a clean-but-ahead/divergent local version as
     * a conflict copy first. (Dirty local content needs no extra
     * snapshot here: [applyRemoteChange] already merges/conflict-copies
     * it, and the forced file's caller holds its own snapshot.)
     */
    private suspend fun applyResyncChange(change: ChangeItem, forceFileId: String?) {
        val existing = dao.stateFor(change.fileId)
        if (existing != null && existing.isDeleted &&
            change.op != "delete" && change.deletedAt == null &&
            existing.revision > change.revision
        ) {
            // Local delete is newer than the remote latest the server
            // still has (its delete commit was lost in a fork/restore):
            // do not resurrect the file from the older upsert.
            onEvent(
                "full_resync_local_delete_ahead:${existing.path}" +
                    ":local_revision=${existing.revision}" +
                    ":remote_revision=${change.revision}"
            )
            return
        }
        var aheadSnapshot: File? = null
        var aheadPath: String? = null
        if (existing != null && !existing.isDeleted &&
            forceFileId != change.fileId &&
            existing.versionId.isNotEmpty() &&
            existing.versionId != change.versionId &&
            existing.revision >= change.revision
        ) {
            val file = fileFor(existing.path)
            if (file.isFile && !isLocalDirty(existing, file)) {
                aheadSnapshot = snapshotLocalFile(file)
                aheadPath = existing.path
            }
        }
        try {
            applyRemoteChange(change, forceFileId)
            if (aheadSnapshot != null && aheadPath != null) {
                val refreshed = dao.stateFor(change.fileId)
                val remoteHash = refreshed?.takeIf { !it.isDeleted }?.wholePlainSha256
                if (sha256HexStreaming(aheadSnapshot) != remoteHash) {
                    onEvent("full_resync_local_ahead_preserved:$aheadPath")
                    saveConflictCopyFromFile(aheadPath, aheadSnapshot)
                }
            }
        } finally {
            aheadSnapshot?.delete()
        }
    }

    /**
     * Reconciles tracked files the resync replay never mentioned.
     * They are kept (see [fullResyncReplay] for why absence is not proof of
     * deletion); unsynced local edits among them are reported so the
     * preservation is visible, and remain for scan/watcher to upload.
     */
    private suspend fun reconcileAbsentAfterResync(remoteFileIds: Set<String>) {
        val absent = dao.stateSummariesForVault(vaultId)
            .filter { !it.isDeleted && it.fileId !in remoteFileIds }
        if (absent.isEmpty()) return
        var dirty = 0
        for (summary in absent) {
            val state = dao.stateFor(summary.fileId) ?: continue
            val file = fileFor(state.path)
            if (file.isFile && isLocalDirty(state, file)) {
                dirty++
                onEvent("full_resync_local_unsynced_preserved:${state.path}")
            }
        }
        onEvent("full_resync_local_absent_kept:count=${absent.size}:dirty=$dirty")
    }

    private fun isSessionRevoked(e: Exception): Boolean =
        e is ApiException && (e.code == "session_revoked" || (e.status == 401 && e.code != "unauthorized"))

    private fun isTransient(e: Exception): Boolean = when (e) {
        // status 0 + network_* = transport failure (timeout/reset):
        // no definitive server answer, retry on the next pull/scan.
        is ApiException -> e.status >= 500 || e.status == 429 || e.status == 408 ||
            (e.status == 0 && e.code.startsWith("network_"))
        is IOException -> true
        else -> false
    }

    private suspend fun advanceCursorMonotonic(cursor: Long) {
        dao.advanceCursor(vaultId, cursor, nowMillis())
    }

    /**
     * After a successful commit, pull instead of jumping the cursor to the
     * commit response cursor. Server semantics (rsync-server coordinator):
     * the changelog cursor is a per-vault AUTOINCREMENT, globally monotonic
     * across devices, and the commit response cursor is the rowid of *our*
     * changelog row. Another device's commit that landed after our last
     * pull but before ours therefore has a smaller cursor; advancing
     * straight to our cursor would skip it forever. Pulling applies those
     * intervening changes in order; our own echo is skipped in
     * applyRemoteChange by matching versionId/revision against local state.
     * A failed pull leaves the cursor behind (nothing is skipped) and the
     * next pull/WS/start retries; the commit itself already succeeded, so
     * the failure is reported as an event, not thrown as an upload failure.
     */
    private suspend fun pullAfterCommit(commitCursor: Long) {
        if (vaultDeleted) return
        if (pullDepth > 0) {
            // A pull loop is already on the stack (this commit came from
            // conflict resolution while applying a change). That loop keeps
            // fetching past the change being applied, and the cursor is
            // never advanced over the intervening rows, so nothing is
            // skipped even if this commit is only picked up by a later pull.
            return
        }
        if (deferPullDepth > 0) {
            deferredPullCursor = maxOf(deferredPullCursor ?: commitCursor, commitCursor)
            return
        }
        try {
            pullChangesInternal(forceFileId = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!noteApiError(e)) {
                onEvent("pull_after_commit_failed:$commitCursor:${e.message}")
            }
        }
    }

    private suspend fun flushDeferredPullAfterCommit() {
        val cursor = deferredPullCursor ?: return
        deferredPullCursor = null
        pullAfterCommit(cursor)
    }

    private suspend fun applyRemoteChange(change: ChangeItem, forceFileId: String?) {
        val existingById = dao.stateFor(change.fileId)
        // Already-applied change (typically our own commit echo seen by the
        // pull-after-commit): the local state already records this exact
        // version, so re-applying would at best re-download and at worst
        // treat a newer local edit as a conflict against ourselves.
        if (existingById != null && existingById.versionId.isNotEmpty() &&
            existingById.versionId == change.versionId &&
            existingById.revision >= change.revision
        ) {
            return
        }
        // Snapshot fields are null when the version this changelog row
        // points at was purged (protocol 4.5). A purged delete is still
        // fully applicable by fileId against local state; a purged
        // upsert's content is gone and the version was superseded (or
        // the file later deleted), so it is acknowledged, not treated
        // as a poison change that wedges/skips with data loss.
        val normalizedPath = change.encryptedPath?.let {
            E2eeEngine.decryptPath(pathKey, vaultId, change.fileId, it)
        }
        val stateAtPath = normalizedPath?.let { dao.stateForPath(vaultId, it) }

        if (change.op == "delete" || change.deletedAt != null) {
            val owner = existingById ?: if (stateAtPath?.fileId == change.fileId) stateAtPath else null
            if (owner != null) {
                // Preserve unsynced local edits before honouring the remote
                // delete: a dirty file is first saved (and uploaded) as a
                // conflict copy, then the original is removed. When this
                // pull is forced by stale-conflict resolution the caller
                // already holds the local content and resurrects it, so
                // copying here would duplicate it.
                val preserveDirty = forceFileId != change.fileId
                val conflictSnapshots = mutableListOf<Pair<String, File>>()
                val savedHashes = mutableSetOf<String>()
                for (candidate in listOfNotNull(owner.path, normalizedPath).distinct()) {
                    if (candidate != owner.path && stateAtPath?.fileId != change.fileId) continue
                    val candidateFile = fileFor(candidate)
                    if (!candidateFile.exists() || !candidateFile.isFile) continue
                    if (preserveDirty && isLocalDirty(owner, candidateFile)) {
                        val hash = sha256HexStreaming(candidateFile)
                        if (savedHashes.add(hash)) {
                            conflictSnapshots.add(candidate to snapshotLocalFile(candidateFile))
                        }
                    }
                    suppress(candidate)
                    candidateFile.delete()
                }
                dao.upsertStateAndAdvanceCursor(
                    owner.copy(
                        // Purged snapshot: keep the locally known path
                        // and encrypted fields; only revision/version
                        // and the tombstone flag move.
                        path = normalizedPath ?: owner.path,
                        revision = change.revision,
                        versionId = change.versionId,
                        encryptedPath = change.encryptedPath ?: owner.encryptedPath,
                        encryptedMeta = change.encryptedMeta ?: owner.encryptedMeta,
                        ciphertextBytes = change.ciphertextBytes ?: owner.ciphertextBytes,
                        isDeleted = true,
                        baseContentEncrypted = null,
                        localMtimeMs = 0,
                        localSizeBytes = 0,
                        updatedAt = nowMillis()
                    ),
                    change.cursor,
                    nowMillis()
                )
                for ((candidate, snapshot) in conflictSnapshots) {
                    try {
                        saveConflictCopyFromFile(candidate, snapshot)
                    } finally {
                        snapshot.delete()
                    }
                }
            }
            return
        }

        val encryptedMeta = change.encryptedMeta
        if (normalizedPath == null || encryptedMeta == null ||
            change.chunks == null
        ) {
            // Purged upsert/restore snapshot: nothing downloadable
            // remains for this version. A later change for the same
            // file (its successor, or its delete) carries the current
            // state; acknowledging this row lets the cursor advance
            // without recording a poison skip.
            onEvent(
                "change_snapshot_purged:cursor=${change.cursor}" +
                    ":fileId=${change.fileId}:op=${change.op}"
            )
            return
        }
        // A tracked path differing only by case would alias this file
        // on a case-insensitive filesystem. The remote variant is
        // preserved as a conflict copy below instead of being skipped
        // as a poison change (which advanced the cursor and lost it).
        val caseVariant = dao.caseVariantStates(vaultId, normalizedPath)
            .firstOrNull { it.fileId != change.fileId && !it.isDeleted }
        if (hasSymlinkAncestor(normalizedPath)) {
            throw IllegalStateException("symlink_ancestor:$normalizedPath")
        }
        val target = fileFor(normalizedPath)

        val meta = E2eeEngine.decryptMeta(pathKey, vaultId, change.fileId, encryptedMeta)
        // Integrity gate before any network/disk work; failure here is a
        // poison change (skipped by the pull loop, nothing recorded).
        validateDownloadMeta(change, meta)
        val downloaded = downloadToTempFile(change, meta)
        var downloadedConsumed = false
        try {
            if (caseVariant != null) {
                // Preserve the remote variant at a conflict path and
                // rename-commit it there under its own fileId, so both
                // files survive and the cursor can advance. The state
                // is recorded at the conflict path with the whole-file
                // hash blanked: that forces the upload below (and any
                // later scan, if it fails) to actually commit the
                // rename instead of taking the unchanged fast path.
                val destination = uniqueConflictPath(normalizedPath)
                val dirtySnapshot = if (forceFileId != change.fileId &&
                    existingById != null && !existingById.isDeleted
                ) {
                    fileFor(existingById.path)
                        .takeIf { it.isFile && isLocalDirty(existingById, it) }
                        ?.let { snapshotLocalFile(it) }
                } else {
                    null
                }
                try {
                    writeAtomicFromFile(
                        destination, fileFor(destination), downloaded.file,
                        moveSource = true
                    )
                    downloadedConsumed = true
                    val preservedState = buildRemoteState(
                        change, destination, meta, downloaded
                    ).copy(wholePlainSha256 = "", localMtimeMs = 0L)
                    dao.upsertStateAndAdvanceCursor(
                        preservedState, change.cursor, nowMillis()
                    )
                    onEvent(
                        "path_case_collision_preserved:$normalizedPath" +
                            " vs ${caseVariant.path} -> $destination"
                    )
                    val oldPath = existingById?.path?.takeIf {
                        it != destination &&
                            it.lowercase() != caseVariant.path.lowercase()
                    }
                    if (oldPath != null) {
                        val oldFile = fileFor(oldPath)
                        if (oldFile.exists()) {
                            suppress(oldPath)
                            oldFile.delete()
                        }
                    }
                    if (dirtySnapshot != null && existingById != null &&
                        sha256HexStreaming(dirtySnapshot) != downloaded.wholeSha256
                    ) {
                        saveConflictCopyFromFile(existingById.path, dirtySnapshot)
                    }
                    try {
                        handleLocalUpsertInternal(destination, forceReencrypt = false)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Content and state are already preserved
                        // locally; the next scan retries the rename.
                        onEvent("case_collision_rename_failed:$destination:${e.message}")
                    }
                } finally {
                    dirtySnapshot?.delete()
                }
                return
            }
            // Remote rename: the tracked local file still lives at oldPath. A
            // clean old file is simply removed once the new path is written
            // (move semantics, watcher suppressed); only a dirty old file goes
            // through conflict handling, reading its content from the old path.
            val oldPath = existingById?.path?.takeIf { it != normalizedPath }
            val trackedDirty = existingById != null && run {
                when {
                    oldPath != null -> isLocalDirty(existingById, fileFor(oldPath))
                    existingById.isDeleted ->
                        target.exists() && target.isFile && !isSuppressed(normalizedPath)
                    !target.exists() || !target.isFile -> false
                    isSuppressed(normalizedPath) -> false
                    else -> isLocalDirty(existingById, target)
                }
            }
            val otherTrackedAtPath = stateAtPath != null && stateAtPath.fileId != change.fileId
            val untrackedCollision = existingById == null && stateAtPath == null &&
                target.exists() && target.isFile

            if (forceFileId != change.fileId && (trackedDirty || otherTrackedAtPath)) {
                // Snapshot local content (streaming) before overwriting.
                val localSnapshot: File? = when {
                    trackedDirty && oldPath != null ->
                        fileFor(oldPath).takeIf { it.exists() && it.isFile }
                            ?.let { snapshotLocalFile(it) }
                    target.exists() && target.isFile -> snapshotLocalFile(target)
                    else -> null
                }
                // A different tracked file displaced at the destination (when
                // the conflict content came from the old path) is preserved too.
                val displacedSnapshot: File? = if (otherTrackedAtPath && trackedDirty &&
                    oldPath != null && target.exists() && target.isFile
                ) {
                    snapshotLocalFile(target)
                } else {
                    null
                }
                try {
                    writeAtomicFromFile(normalizedPath, target, downloaded.file, moveSource = true)
                    downloadedConsumed = true
                    val newState = buildRemoteState(change, normalizedPath, meta, downloaded)
                    dao.upsertStateAndAdvanceCursor(newState, change.cursor, nowMillis())
                    if (localSnapshot != null) {
                        preserveLocalConflict(
                            normalizedPath, change.fileId, localSnapshot, downloaded, existingById
                        )
                    }
                    if (oldPath != null) {
                        val oldFile = fileFor(oldPath)
                        if (oldFile.exists()) {
                            suppress(oldPath)
                            oldFile.delete()
                        }
                    }
                    if (displacedSnapshot != null &&
                        sha256HexStreaming(displacedSnapshot) != downloaded.wholeSha256
                    ) {
                        saveConflictCopyFromFile(normalizedPath, displacedSnapshot)
                    }
                } finally {
                    localSnapshot?.delete()
                    displacedSnapshot?.delete()
                }
                return
            }

            var pendingConflictSnapshot: File? = null
            if (untrackedCollision) {
                if (sha256HexStreaming(target) != downloaded.wholeSha256) {
                    pendingConflictSnapshot = snapshotLocalFile(target)
                }
            }
            try {
                // Write the decrypted remote file atomically and suppress watcher echo.
                writeAtomicFromFile(normalizedPath, target, downloaded.file, moveSource = true)
                downloadedConsumed = true
                if (oldPath != null) {
                    val oldFile = fileFor(oldPath)
                    if (oldFile.exists()) {
                        suppress(oldPath)
                        oldFile.delete()
                    }
                }
                val newState = buildRemoteState(change, normalizedPath, meta, downloaded)
                dao.upsertStateAndAdvanceCursor(newState, change.cursor, nowMillis())
                onEvent("downloaded:$normalizedPath")
                if (pendingConflictSnapshot != null) {
                    saveConflictCopyFromFile(normalizedPath, pendingConflictSnapshot)
                }
            } finally {
                pendingConflictSnapshot?.delete()
            }
        } finally {
            if (!downloadedConsumed) downloaded.file.delete()
        }
    }

    /**
     * Preserves the local side of a remote-vs-dirty conflict: three-way
     * merge when both sides are small text, otherwise a conflict copy.
     * [downloaded] content is already written at [normalizedPath].
     */
    private suspend fun preserveLocalConflict(
        normalizedPath: String,
        fileId: String,
        localSnapshot: File,
        downloaded: DownloadedContent,
        existingById: LocalSyncState?
    ) {
        if (sha256HexStreaming(localSnapshot) == downloaded.wholeSha256) return
        val base = existingById?.baseContentEncrypted?.let {
            try {
                E2eeEngine.decryptBaseSnapshot(contentKey, vaultId, fileId, it)
            } catch (_: Exception) {
                null
            }
        }
        if (localSnapshot.length() <= MERGE_MAX_BYTES &&
            downloaded.sizeBytes <= MERGE_MAX_BYTES
        ) {
            val remoteBytes = fileFor(normalizedPath).readBytes()
            resolveConflictContent(
                normalizedPath, fileId, localSnapshot.readBytes(), remoteBytes, base
            )
        } else {
            saveConflictCopyFromFile(normalizedPath, localSnapshot)
        }
    }

    private class DownloadedContent(
        val file: File,
        val sizeBytes: Long,
        val wholeSha256: String,
        val baseSnapshot: ByteArray?
    )

    private fun buildRemoteState(
        change: ChangeItem,
        normalizedPath: String,
        meta: EncryptedMetaPlain,
        downloaded: DownloadedContent
    ): LocalSyncState {
        val target = fileFor(normalizedPath)
        val chunks = requireNotNull(change.chunks) { "purged snapshot for ${change.fileId}" }
        val refs = chunks.mapIndexed { index, cipherHash ->
            ChunkRef(cipherHash, meta.chunkPlainHashes[index])
        }
        return LocalSyncState(
            fileId = change.fileId,
            vaultId = vaultId,
            path = normalizedPath,
            revision = change.revision,
            versionId = change.versionId,
            encryptedPath = requireNotNull(change.encryptedPath),
            encryptedMeta = requireNotNull(change.encryptedMeta),
            ciphertextBytes = requireNotNull(change.ciphertextBytes),
            localMtimeMs = if (target.exists()) target.lastModified() else meta.clientMtimeMs,
            localSizeBytes = downloaded.sizeBytes,
            wholePlainSha256 = downloaded.wholeSha256,
            chunksJson = encodeChunks(refs),
            isDeleted = false,
            baseContentEncrypted = downloaded.baseSnapshot,
            updatedAt = nowMillis()
        )
    }

    /**
     * Downloads and decrypts [change] into a temp file with bounded
     * parallelism (positional writes, so chunks can complete out of
     * order). Every chunk is verified: wire length, ciphertext hash,
     * plaintext length (full CHUNK_SIZE except the last chunk), and the
     * mandatory plaintext hash from the authenticated meta. The total
     * length must equal meta.plainSizeBytes. Any mismatch deletes the
     * temp file and throws; nothing reaches the target path.
     */
    private suspend fun downloadToTempFile(
        change: ChangeItem,
        meta: EncryptedMetaPlain
    ): DownloadedContent {
        tmpDir.mkdirs()
        val temp = File(tmpDir, "dl-${newFileId()}")
        try {
            RandomAccessFile(temp, "rw").use { raf ->
                raf.setLength(meta.plainSizeBytes)
                val channel = raf.channel
                coroutineScope {
                    val chunks = requireNotNull(change.chunks) {
                        "purged snapshot for ${change.fileId}"
                    }
                    chunks.mapIndexed { index, hash ->
                        async {
                            downloadSemaphore.withPermit {
                                val expectedPlainSize =
                                    expectedChunkPlainSize(meta.plainSizeBytes, index)
                                val wire = api.downloadBlob(vaultId, hash)
                                if (wire.size != expectedPlainSize + CHUNK_WIRE_OVERHEAD_BYTES) {
                                    throw IllegalStateException(
                                        "blob wire length ${wire.size} != expected " +
                                            "${expectedPlainSize + CHUNK_WIRE_OVERHEAD_BYTES} " +
                                            "at index $index for ${change.fileId}"
                                    )
                                }
                                if (sha256Hex(wire) != hash) {
                                    throw IllegalStateException("blob hash mismatch for $hash")
                                }
                                val plain = E2eeEngine.decryptChunk(
                                    contentKey, vaultId, change.fileId, index, wire
                                )
                                if (plain.size != expectedPlainSize) {
                                    throw IllegalStateException(
                                        "chunk plaintext length ${plain.size} != expected " +
                                            "$expectedPlainSize at index $index for ${change.fileId}"
                                    )
                                }
                                if (sha256Hex(plain) != meta.chunkPlainHashes[index]) {
                                    throw IllegalStateException(
                                        "chunk plaintext hash mismatch at index $index for ${change.fileId}"
                                    )
                                }
                                val buffer = ByteBuffer.wrap(plain)
                                var position = index.toLong() * E2eeEngine.CHUNK_SIZE
                                while (buffer.hasRemaining()) {
                                    position += channel.write(buffer, position)
                                }
                            }
                        }
                    }.awaitAll()
                }
                raf.channel.force(true)
            }
            if (temp.length() != meta.plainSizeBytes) {
                throw IllegalStateException(
                    "downloaded length ${temp.length()} != plainSizeBytes ${meta.plainSizeBytes} " +
                        "for ${change.fileId}"
                )
            }
            val wholeSha256 = sha256HexStreaming(temp)
            val baseSnapshot = if (meta.plainSizeBytes <= BASE_SNAPSHOT_MAX_BYTES) {
                val bytes = temp.readBytes()
                if (ThreeWayMerge.isProbablyText(bytes)) {
                    E2eeEngine.encryptBaseSnapshot(contentKey, vaultId, change.fileId, bytes)
                } else {
                    null
                }
            } else {
                null
            }
            return DownloadedContent(temp, meta.plainSizeBytes, wholeSha256, baseSnapshot)
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    // -----------------------------------------------------------------------
    // Filesystem helpers
    // -----------------------------------------------------------------------

    private fun writeAtomic(normalizedPath: String, target: File, bytes: ByteArray) {
        suppress(normalizedPath)
        if (hasSymlinkAncestor(normalizedPath)) {
            throw IllegalStateException("symlink_ancestor:$normalizedPath")
        }
        target.parentFile?.mkdirs()
        tmpDir.mkdirs()
        val temp = File(tmpDir, "tmp-${newFileId()}")
        FileOutputStream(temp).use { output ->
            output.write(bytes)
            output.channel.force(true)
        }
        moveIntoPlace(temp, target) {
            FileOutputStream(target).use { out ->
                out.write(bytes)
                out.channel.force(true)
            }
        }
    }

    /**
     * Atomically places [source] at [target] (same filesystem: temp dir
     * lives under the root). With [moveSource] the source is consumed;
     * otherwise it is first copied to a temp file so the caller's
     * snapshot survives.
     */
    private fun writeAtomicFromFile(
        normalizedPath: String,
        target: File,
        source: File,
        moveSource: Boolean
    ) {
        suppress(normalizedPath)
        if (hasSymlinkAncestor(normalizedPath)) {
            throw IllegalStateException("symlink_ancestor:$normalizedPath")
        }
        target.parentFile?.mkdirs()
        tmpDir.mkdirs()
        val staged = if (moveSource) {
            source
        } else {
            File(tmpDir, "tmp-${newFileId()}").also { copyFileStreaming(source, it) }
        }
        moveIntoPlace(staged, target) { copyFileStreaming(staged, target) }
    }

    /**
     * Renames a fully-written, fsynced [temp] onto [target] and fsyncs
     * the parent directory, so a crash cannot leave a torn/empty file
     * at the synced path. The copy fallback first deletes [target] so
     * it can never write through a symlink sitting at the target path.
     */
    private fun moveIntoPlace(temp: File, target: File, copyFallback: () -> Unit) {
        try {
            Files.move(
                temp.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                if (isSymlink(target)) target.delete()
                copyFallback()
                temp.delete()
            }
        }
        fsyncDir(target.parentFile)
    }

    private companion object {
        const val SUPPRESS_MS = 500L
        const val PERIODIC_PULL_INTERVAL_MS = 60_000L
        const val PERIODIC_PULL_WS_HEALTHY_EVERY = 5L
        const val MAX_CHANGE_ATTEMPTS = 3
        // Base snapshots are kept for every file the merge would
        // accept, so the two caps must match: previously snapshots
        // stopped at 512 KiB while merge allowed 2 MiB, making merge
        // unreachable (no base) for files in between. Trade-off: up to
        // ~2 MiB of encrypted base blob per tracked text file in Room.
        const val MERGE_MAX_BYTES = 2L * 1024 * 1024
        const val BASE_SNAPSHOT_MAX_BYTES = MERGE_MAX_BYTES
        // 413 quota pause: matches the server's 120s quota-reservation
        // double-count window, after which a false positive clears.
        const val QUOTA_PAUSE_MS = 120_000L
        const val DEFAULT_RATE_LIMIT_WAIT_SECONDS = 60L
        const val MAX_RATE_LIMIT_WAIT_SECONDS = 3_600L
        const val RESUME_POLL_MAX_MS = 30_000L
        // Unreferenced-blob GC grace is 120s; if the upload pass ran
        // longer than this, re-check/repair missing blobs pre-commit.
        const val BLOB_GRACE_RECHECK_MS = 90_000L
        // missing_blobs repair rounds per commit (each round only
        // re-uploads the hashes the server named in details.missing).
        const val MAX_MISSING_BLOB_REPAIRS = 3
        // 409 conflict on blob upload = GC claim in progress; brief
        // in-place retries before giving up to the pause machinery.
        const val MAX_BLOB_UPLOAD_CONFLICT_RETRIES = 3
        // Snapshot pagination (protocol §4.6: limit 1..200). The page
        // cap is a runaway-server backstop only; strictly increasing
        // file_ids already guarantee progress per page.
        const val SNAPSHOT_PAGE_LIMIT = 200
        const val SNAPSHOT_MAX_PAGES = 100_000
        // Empty snapshot + more than this many absent tracked files
        // skips absence deletion (see reconcileAbsentAfterSnapshot);
        // matches the scan guard's empty-root threshold.
        const val SNAPSHOT_EMPTY_ABSENT_GUARD_THRESHOLD = 10
    }
}
