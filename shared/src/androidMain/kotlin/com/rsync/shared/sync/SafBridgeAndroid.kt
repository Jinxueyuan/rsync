package com.rsync.shared.sync

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.rsync.shared.AndroidPlatformContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android SAF <-> mirror bridge. See [SafBridge] for the contract and
 * [planBridgeSync] for the reconciliation semantics; this class is the
 * I/O executor around that pure planner.
 *
 * Safety posture, in order:
 *  - Any doubt about the SAF root (permission revoked, provider error,
 *    truncated/failed listing, file changing mid-hash) aborts the
 *    whole round and deletes nothing on either side.
 *  - The mass-delete guard (see [bridgeMassDeleteSuspected]) aborts
 *    the whole round, copies included.
 *  - Writes are staged: mirror writes go to `.sync-tmp/` (invisible to
 *    the engine) then atomic-rename into place; SAF writes go to a
 *    temp document in the target directory, then the old target is
 *    deleted and the temp renamed over it. A crash between SAF delete
 *    and rename is recovered next round from the temp document (its
 *    name encodes the target name), before planning, so the missing
 *    target is never misread as a user deletion.
 *  - Content is hash-verified while streaming; a source that changes
 *    mid-copy fails that action instead of landing torn content.
 *
 * State (last-consistent baseline) lives in
 * `filesDir/saf-bridge/<vaultId>.json`, never inside the mirror (the
 * engine would sync it) and never inside the SAF tree.
 */
actual fun createSafBridge(
    vaultId: String,
    treeUri: String,
    mirrorDir: File,
    onEvent: (String) -> Unit
): SafBridge? {
    val uri = try {
        Uri.parse(treeUri)
    } catch (_: Exception) {
        return null
    }
    // Only a genuine tree URI can be bridged; anything else is a
    // programming/configuration error the caller must fix, hence null.
    // A missing persisted permission is NOT null: the bridge reports
    // saf_permission_lost and resumes by itself once re-granted.
    if (uri.scheme != ContentResolver.SCHEME_CONTENT ||
        !DocumentsContract.isTreeUri(uri)
    ) {
        return null
    }
    return AndroidSafBridge(vaultId, uri, mirrorDir, onEvent)
}


private const val DEBOUNCE_MS = 800L
private const val PERIODIC_MS = 20_000L
private const val MAX_BACKOFF_MS = 300_000L
private const val MAX_ROUND_ITERATIONS = 3


private class AndroidSafBridge(
    private val vaultId: String,
    private val treeUri: Uri,
    private val mirrorDir: File,
    private val onEvent: (String) -> Unit
) : SafBridge {

    private val running = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)
    private val roundMutex = Mutex()
    private val scheduleLock = Any()

    // Activity accounting for the FGS notification (see
    // SafBridge.isSyncing). Guarded by scheduleLock; recomputed into
    // _isSyncing on every transition so a state change is never
    // swallowed by debouncing.
    private val _isSyncing = MutableStateFlow(false)
    override val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()
    private var debouncePending = false
    private var explicitRoundPending = false
    private var explicitRoundRunning = false
    private var executingActions = false

    private fun refreshSyncingLocked() {
        _isSyncing.value = running.get() &&
            (debouncePending || explicitRoundPending ||
                explicitRoundRunning || executingActions)
    }

    @Volatile
    private var scope: CoroutineScope? = null
    private var debounceJob: Job? = null
    private var periodicJob: Job? = null

    @Volatile
    private var observer: ContentObserver? = null

    @Volatile
    private var consecutiveFailures = 0

    @Volatile
    private var permissionLostReported = false

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        registerObserverIfPossible()
        synchronized(scheduleLock) {
            explicitRoundPending = true
            refreshSyncingLocked()
        }
        // Full reconciliation first, then periodic safety net. The
        // ContentObserver covers SAF-side edits between periods;
        // mirror-side (engine) changes are picked up by the period or
        // an explicit syncNow() from the integrator.
        newScope.launch { runRounds() }
        periodicJob = newScope.launch {
            while (isActive) {
                delay(periodicDelayMs())
                if (running.get()) runRounds()
            }
        }
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        unregisterObserver()
        synchronized(scheduleLock) {
            debounceJob?.cancel()
            debounceJob = null
        }
        periodicJob?.cancel()
        periodicJob = null
        scope?.cancel()
        scope = null
        pending.set(false)
        synchronized(scheduleLock) {
            debouncePending = false
            explicitRoundPending = false
            explicitRoundRunning = false
            executingActions = false
            refreshSyncingLocked()
        }
    }

    override fun syncNow() {
        if (!running.get()) return
        scheduleDebounced()
    }

    // ------------------------------------------------------------------
    // Scheduling: debounce + single-flight with a pending flag.
    // ------------------------------------------------------------------

    private fun scheduleDebounced() {
        val currentScope = scope ?: return
        synchronized(scheduleLock) {
            // Counted from the request, through the debounce, until
            // the round it triggers has finished.
            debouncePending = true
            explicitRoundPending = true
            refreshSyncingLocked()
            debounceJob?.cancel()
            debounceJob = currentScope.launch {
                delay(DEBOUNCE_MS)
                synchronized(scheduleLock) {
                    debouncePending = false
                    refreshSyncingLocked()
                }
                runRounds()
            }
        }
    }

    private suspend fun runRounds() {
        if (!roundMutex.tryLock()) {
            // A round is already running; make it loop once more so
            // changes that landed mid-round are not missed. Any
            // explicit request stays pending (and "syncing") until
            // that follow-up round runs.
            pending.set(true)
            return
        }
        try {
            do {
                pending.set(false)
                synchronized(scheduleLock) {
                    explicitRoundRunning = explicitRoundPending
                    explicitRoundPending = false
                    refreshSyncingLocked()
                }
                try {
                    runOneRound()
                } finally {
                    synchronized(scheduleLock) {
                        explicitRoundRunning = false
                        executingActions = false
                        refreshSyncingLocked()
                    }
                }
            } while (pending.get() && running.get())
        } finally {
            roundMutex.unlock()
        }
    }

    private fun periodicDelayMs(): Long {
        val failures = consecutiveFailures
        if (failures <= 0) return PERIODIC_MS
        val shifted = PERIODIC_MS shl minOf(failures, 4)
        return minOf(shifted, MAX_BACKOFF_MS)
    }

    private fun registerObserverIfPossible() {
        if (observer != null) return
        val context = AndroidPlatformContext.appContext ?: return
        val newObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (running.get()) scheduleDebounced()
            }
        }
        try {
            context.contentResolver.registerContentObserver(treeUri, true, newObserver)
            observer = newObserver
        } catch (_: Exception) {
            // Observer is an optimization; the periodic scan still runs.
        }
    }

    private fun unregisterObserver() {
        val current = observer ?: return
        observer = null
        try {
            AndroidPlatformContext.appContext?.contentResolver
                ?.unregisterContentObserver(current)
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------
    // One reconciliation round (with bounded convergence iterations).
    // ------------------------------------------------------------------

    private suspend fun runOneRound() {
        if (!running.get()) return
        registerObserverIfPossible()
        val context = AndroidPlatformContext.appContext
        if (context == null) {
            onEvent("saf_unavailable:context_not_ready")
            consecutiveFailures++
            return
        }
        if (!hasPersistedPermission(context)) {
            if (!permissionLostReported) {
                permissionLostReported = true
                onEvent("saf_permission_lost")
            }
            consecutiveFailures++
            return
        }
        permissionLostReported = false

        try {
            val root = DocumentFile.fromTreeUri(context, treeUri)
            if (root == null || !root.exists() || !root.isDirectory) {
                throw BridgeAbort("root_missing")
            }
        } catch (e: BridgeAbort) {
            onEvent("saf_unavailable:${e.message}")
            consecutiveFailures++
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            if (!permissionLostReported) {
                permissionLostReported = true
                onEvent("saf_permission_lost")
            }
            consecutiveFailures++
            return
        } catch (e: Exception) {
            onEvent("saf_unavailable:${e.javaClass.simpleName}")
            consecutiveFailures++
            return
        }

        var totalApplied = 0
        var hadFailure = false
        try {
            val state = loadState(context)
            var iteration = 0
            while (iteration < MAX_ROUND_ITERATIONS && running.get()) {
                iteration++
                val round = scanAndPlan(context, state)
                if (round == null) {
                    // Mass-delete guard: abort the whole round. See
                    // bridgeMassDeleteSuspected for why copies are
                    // suppressed too. Not counted as a failure: the
                    // periodic check should stay at full cadence so
                    // sync resumes promptly once listings look sane.
                    onEvent("saf_mass_delete_guard")
                    return
                }
                if (round.actions.isEmpty()) break
                // A periodic round that found work counts as syncing
                // while it applies it (see SafBridge.isSyncing).
                synchronized(scheduleLock) {
                    executingActions = true
                    refreshSyncingLocked()
                }
                val result = execute(context, round, state)
                totalApplied += result.applied
                if (result.stateDirty) saveState(context, state)
                if (result.failures > 0) {
                    hadFailure = true
                    break
                }
                // Loop to converge multi-step cases (e.g. files deleted
                // this iteration make their directory removable next).
            }
        } catch (e: BridgeAbort) {
            onEvent("saf_unavailable:${e.message}")
            consecutiveFailures++
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            if (!permissionLostReported) {
                permissionLostReported = true
                onEvent("saf_permission_lost")
            }
            consecutiveFailures++
            return
        } catch (e: Exception) {
            onEvent("saf_unavailable:${e.javaClass.simpleName}")
            consecutiveFailures++
            return
        }

        if (hadFailure) {
            consecutiveFailures++
        } else {
            consecutiveFailures = 0
            onEvent("saf_synced:$totalApplied")
        }
    }

    private fun hasPersistedPermission(context: Context): Boolean =
        context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isReadPermission && it.isWritePermission
        }

    // ------------------------------------------------------------------
    // Scanning + planning
    // ------------------------------------------------------------------

    private val scanner = SafTreeScanner(treeUri, mirrorDir)

    private val executor = SafActionExecutor(
        treeUri = treeUri,
        mirrorDir = mirrorDir,
        scanner = scanner,
        isRunning = { running.get() },
        onPermissionLost = {
            if (!permissionLostReported) {
                permissionLostReported = true
                onEvent("saf_permission_lost")
            }
        },
        onEvent = onEvent
    )

    /** Returns null when the mass-delete guard trips. */
    private fun scanAndPlan(
        context: Context,
        state: MutableMap<String, BridgeStateEntry>
    ): SafRound? {
        executor.cleanupMirrorTemps()
        val safNodes = scanner.scanSaf(context)
        executor.recoverOrCleanSafTemps(context, safNodes)
        val mirrorFiles = scanner.scanMirror()

        val safEntries = HashMap<String, BridgeEntry>()
        for ((path, node) in safNodes) {
            safEntries[path] = BridgeEntry(
                path = path,
                isDirectory = node.isDirectory,
                size = if (node.isDirectory) 0 else node.size,
                modifiedMs = node.modifiedMs,
                hash = if (node.isDirectory) null else scanner.hashSafIfNeeded(context, path, node, state)
            )
        }
        val mirrorEntries = HashMap<String, BridgeEntry>()
        for ((path, file) in mirrorFiles) {
            val isDir = file.isDirectory
            mirrorEntries[path] = BridgeEntry(
                path = path,
                isDirectory = isDir,
                size = if (isDir) 0 else file.length(),
                modifiedMs = file.lastModified(),
                hash = if (isDir) null else scanner.hashMirrorIfNeeded(path, file, state)
            )
        }

        val stateFileCount = state.values.count { it.hash.isNotEmpty() }
        val safFileCount = safEntries.values.count { !it.isDirectory }
        val mirrorFileCount = mirrorEntries.values.count { !it.isDirectory }
        if (bridgeMassDeleteSuspected(stateFileCount, safFileCount, mirrorFileCount)) {
            return null
        }

        val actions = planBridgeSync(safEntries, mirrorEntries, state)
        return SafRound(safEntries, mirrorEntries, safNodes, mirrorFiles, actions)
    }

    private fun execute(
        context: Context,
        round: SafRound,
        state: MutableMap<String, BridgeStateEntry>
    ): SafExecResult = executor.execute(context, round, state)

    private fun loadState(context: Context): MutableMap<String, BridgeStateEntry> =
        SafBridgeStateStore.load(context, vaultId) {
            onEvent("saf_unavailable:state_reset")
        }

    private fun saveState(context: Context, state: Map<String, BridgeStateEntry>) =
        SafBridgeStateStore.save(context, vaultId, state)
}
