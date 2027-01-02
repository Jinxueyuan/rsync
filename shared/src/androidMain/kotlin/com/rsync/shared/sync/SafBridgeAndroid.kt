package com.rsync.shared.sync

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.rsync.shared.AndroidPlatformContext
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
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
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

private const val BUFFER_SIZE = 64 * 1024
private const val DEBOUNCE_MS = 800L
private const val PERIODIC_MS = 20_000L
private const val MAX_BACKOFF_MS = 300_000L
private const val MAX_ROUND_ITERATIONS = 3
private const val MAX_DEPTH = 64
private const val MAX_ENTRIES = 200_000
private const val TEMP_PREFIX = ".rsync-bridge-tmp-"
private val INTERNAL_ROOT_NAMES = setOf(".sync-tmp", ".rsync-state")

private class BridgeAbort(message: String) : Exception(message)

private data class SafNode(
    val docId: String,
    val uri: Uri,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedMs: Long
)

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

    private class Round(
        val safEntries: Map<String, BridgeEntry>,
        val mirrorEntries: Map<String, BridgeEntry>,
        val safNodes: MutableMap<String, SafNode>,
        val mirrorFiles: Map<String, File>,
        val actions: List<BridgeAction>
    )

    /** Returns null when the mass-delete guard trips. */
    private fun scanAndPlan(
        context: Context,
        state: MutableMap<String, BridgeStateEntry>
    ): Round? {
        cleanupMirrorTemps()
        val safNodes = scanSaf(context)
        recoverOrCleanSafTemps(context, safNodes)
        val mirrorFiles = scanMirror()

        val safEntries = HashMap<String, BridgeEntry>()
        for ((path, node) in safNodes) {
            safEntries[path] = BridgeEntry(
                path = path,
                isDirectory = node.isDirectory,
                size = if (node.isDirectory) 0 else node.size,
                modifiedMs = node.modifiedMs,
                hash = if (node.isDirectory) null else hashSafIfNeeded(context, path, node, state)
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
                hash = if (isDir) null else hashMirrorIfNeeded(path, file, state)
            )
        }

        val stateFileCount = state.values.count { it.hash.isNotEmpty() }
        val safFileCount = safEntries.values.count { !it.isDirectory }
        val mirrorFileCount = mirrorEntries.values.count { !it.isDirectory }
        if (bridgeMassDeleteSuspected(stateFileCount, safFileCount, mirrorFileCount)) {
            return null
        }

        val actions = planBridgeSync(safEntries, mirrorEntries, state)
        return Round(safEntries, mirrorEntries, safNodes, mirrorFiles, actions)
    }

    /**
     * Recursive SAF listing via DocumentsContract children cursors
     * (DocumentFile.listFiles() issues a query per child attribute and
     * is far slower). Any provider error aborts the round: a partial
     * listing must never be mistaken for deletions.
     */
    private fun scanSaf(context: Context): MutableMap<String, SafNode> {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val nodes = mutableMapOf<String, SafNode>()
        val visitedDocIds = mutableSetOf(rootDocId)
        // Stack of (docId, relative dir path, depth).
        val stack = ArrayDeque<Triple<String, String, Int>>()
        stack.addLast(Triple(rootDocId, "", 0))
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        while (stack.isNotEmpty()) {
            val (parentDocId, parentPath, depth) = stack.removeLast()
            if (depth > MAX_DEPTH) throw BridgeAbort("tree_too_deep")
            val childrenUri =
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val cursor = try {
                resolver.query(childrenUri, projection, null, null, null)
            } catch (e: SecurityException) {
                throw e
            } catch (e: Exception) {
                throw BridgeAbort("scan_failed:${e.javaClass.simpleName}")
            } ?: throw BridgeAbort("scan_failed:null_cursor")
            cursor.use {
                val idIdx = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val msIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (it.moveToNext()) {
                    val docId = it.getString(idIdx) ?: continue
                    val rawName = it.getString(nameIdx) ?: continue
                    val name = normalizeSegment(rawName) ?: continue
                    if (parentPath.isEmpty() && name in INTERNAL_ROOT_NAMES) continue
                    val path = if (parentPath.isEmpty()) name else "$parentPath/$name"
                    if (nodes.containsKey(path)) continue // NFC collision: first wins
                    if (!visitedDocIds.add(docId)) continue // provider cycle guard
                    if (nodes.size >= MAX_ENTRIES) throw BridgeAbort("tree_too_large")
                    val mime = it.getString(mimeIdx)
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (sizeIdx >= 0 && !it.isNull(sizeIdx)) it.getLong(sizeIdx) else 0L
                    val ms = if (msIdx >= 0 && !it.isNull(msIdx)) it.getLong(msIdx) else 0L
                    nodes[path] = SafNode(
                        docId = docId,
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                        isDirectory = isDir,
                        size = size,
                        modifiedMs = ms
                    )
                    if (isDir) stack.addLast(Triple(docId, path, depth + 1))
                }
            }
        }
        return nodes
    }

    /**
     * Mirror listing. Skips engine-internal root dirs, bridge temps and
     * symlinks (never followed, matching the engine's policy).
     */
    private fun scanMirror(): Map<String, File> {
        if (!mirrorDir.exists()) {
            // The integrator owns creating the mirror; if it vanished
            // we recreate it empty and let the mass-delete guard /
            // planner decide (state baseline protects the SAF side).
            mirrorDir.mkdirs()
        }
        if (!mirrorDir.isDirectory) throw BridgeAbort("mirror_not_directory")
        val result = mutableMapOf<String, File>()
        val stack = ArrayDeque<Pair<File, String>>()
        stack.addLast(mirrorDir to "")
        while (stack.isNotEmpty()) {
            val (dir, dirPath) = stack.removeLast()
            val children = dir.listFiles()
                ?: throw BridgeAbort("mirror_scan_failed")
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                val name = normalizeSegment(child.name) ?: continue
                if (dirPath.isEmpty() && name in INTERNAL_ROOT_NAMES) continue
                if (name.startsWith(TEMP_PREFIX)) continue
                val path = if (dirPath.isEmpty()) name else "$dirPath/$name"
                if (result.containsKey(path)) continue
                if (result.size >= MAX_ENTRIES) throw BridgeAbort("tree_too_large")
                result[path] = child
                if (child.isDirectory) {
                    if (path.count { it == '/' } + 1 > MAX_DEPTH) {
                        throw BridgeAbort("tree_too_deep")
                    }
                    stack.addLast(child to path)
                }
            }
        }
        return result
    }

    /** NFC-normalize one path segment; reject anything unsafe. */
    private fun normalizeSegment(raw: String): String? {
        if (raw.isEmpty() || raw == "." || raw == "..") return null
        if (raw.contains('/') || raw.contains('\\') || raw.contains('\u0000')) return null
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
        if (normalized.isEmpty() || normalized == "." || normalized == "..") return null
        return normalized
    }

    // ------------------------------------------------------------------
    // Hashing (skipped when size+mtime still match the baseline)
    // ------------------------------------------------------------------

    private fun hashSafIfNeeded(
        context: Context,
        path: String,
        node: SafNode,
        state: Map<String, BridgeStateEntry>
    ): String? {
        val st = state[path]?.takeIf { it.hash.isNotEmpty() }
        if (st != null && node.size == st.safSize &&
            node.modifiedMs > 0 && node.modifiedMs == st.safModifiedMs
        ) {
            return null // planner treats null+matching metadata as unchanged
        }
        val hash = try {
            val input = context.contentResolver.openInputStream(node.uri)
                ?: throw BridgeAbort("saf_open_failed:$path")
            input.use { hashStream(it) }
        } catch (e: BridgeAbort) {
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            throw BridgeAbort("saf_hash_failed:$path")
        }
        // Guard against the document changing while we hashed it.
        val after = statSaf(context, node.uri)
        // Providers may report size 0/null for "unknown"; only a
        // disagreement between two known sizes proves a mid-hash change.
        if (after != null && ((after.first > 0 && node.size > 0 && after.first != node.size) ||
                (node.modifiedMs > 0 && after.second > 0 && after.second != node.modifiedMs))
        ) {
            throw BridgeAbort("changed_during_scan:$path")
        }
        return hash
    }

    private fun hashMirrorIfNeeded(
        path: String,
        file: File,
        state: Map<String, BridgeStateEntry>
    ): String? {
        val st = state[path]?.takeIf { it.hash.isNotEmpty() }
        val sizeBefore = file.length()
        val msBefore = file.lastModified()
        if (st != null && sizeBefore == st.mirrorSize &&
            msBefore > 0 && msBefore == st.mirrorModifiedMs
        ) {
            return null
        }
        val hash = try {
            FileInputStream(file).use { hashStream(it) }
        } catch (e: Exception) {
            throw BridgeAbort("mirror_hash_failed:$path")
        }
        if (file.length() != sizeBefore || file.lastModified() != msBefore) {
            throw BridgeAbort("changed_during_scan:$path")
        }
        return hash
    }

    private fun hashStream(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) digest.update(buffer, 0, read)
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }

    /** (size, modifiedMs) for one SAF document, or null if unqueryable. */
    private fun statSaf(context: Context, uri: Uri): Pair<Long, Long>? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                ),
                null, null, null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val size = if (cursor.isNull(0)) 0L else cursor.getLong(0)
                val ms = if (cursor.isNull(1)) 0L else cursor.getLong(1)
                size to ms
            }
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Temp-document recovery / cleanup
    // ------------------------------------------------------------------

    private fun cleanupMirrorTemps() {
        try {
            val tmpDir = File(mirrorDir, ".sync-tmp")
            tmpDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith(TEMP_PREFIX)) file.delete()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * SAF temp documents left by a crash: if the encoded target is
     * missing in the same directory, the crash happened between
     * deleting the old target and renaming the temp over it — finish
     * the rename now, before planning, so the gap is not misread as a
     * deletion. If the target exists, the temp is stale; delete it.
     * Recovered/removed temps are dropped from [safNodes] and the
     * recovered target is added, so this round plans on reality.
     */
    private fun recoverOrCleanSafTemps(
        context: Context,
        safNodes: MutableMap<String, SafNode>
    ) {
        val temps = safNodes.entries.filter {
            !it.value.isDirectory && it.key.substringAfterLast('/').startsWith(TEMP_PREFIX)
        }
        for ((tempPath, node) in temps) {
            safNodes.remove(tempPath)
            val dir = tempPath.substringBeforeLast('/', "")
            val tempName = tempPath.substringAfterLast('/')
            // Format: TEMP_PREFIX + uuid(36) + "-" + targetName
            val targetName = tempName.removePrefix(TEMP_PREFIX)
                .drop(37)
                .takeIf { it.isNotEmpty() }
                ?.let { normalizeSegment(it) }
            val targetPath = when {
                targetName == null -> null
                dir.isEmpty() -> targetName
                else -> "$dir/$targetName"
            }
            var recovered = false
            if (targetPath != null && !safNodes.containsKey(targetPath) && targetName != null) {
                try {
                    val newUri = DocumentsContract.renameDocument(
                        context.contentResolver, node.uri, targetName
                    )
                    if (newUri != null) {
                        val stat = statSaf(context, newUri)
                        safNodes[targetPath] = SafNode(
                            docId = DocumentsContract.getDocumentId(newUri),
                            uri = newUri,
                            isDirectory = false,
                            size = stat?.first ?: node.size,
                            modifiedMs = stat?.second ?: node.modifiedMs
                        )
                        recovered = true
                    }
                } catch (_: Exception) {
                }
            }
            if (!recovered) {
                try {
                    DocumentsContract.deleteDocument(context.contentResolver, node.uri)
                } catch (_: Exception) {
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Action execution
    // ------------------------------------------------------------------

    private class ExecResult(val applied: Int, val failures: Int, val stateDirty: Boolean)

    private fun execute(
        context: Context,
        round: Round,
        state: MutableMap<String, BridgeStateEntry>
    ): ExecResult {
        var applied = 0
        var failures = 0
        var stateDirty = false
        for (action in round.actions) {
            if (!running.get()) break
            try {
                val changed = executeAction(context, round, state, action)
                applied++
                if (changed) stateDirty = true
                if (action is BridgeAction.ConflictKeepMirrorSaveSafCopy) {
                    onEvent("saf_conflict:${action.path}")
                }
            } catch (e: SecurityException) {
                failures++
                if (!permissionLostReported) {
                    permissionLostReported = true
                    onEvent("saf_permission_lost")
                }
                break
            } catch (e: Exception) {
                failures++
                onEvent("saf_unavailable:action_failed:${action.path}")
            }
        }
        return ExecResult(applied, failures, stateDirty)
    }

    /** Returns true when [state] was modified. Throws on failure. */
    private fun executeAction(
        context: Context,
        round: Round,
        state: MutableMap<String, BridgeStateEntry>,
        action: BridgeAction
    ): Boolean {
        return when (action) {
            is BridgeAction.CopySafToMirror -> {
                copySafToMirror(context, round, state, action.path)
                true
            }
            is BridgeAction.CopyMirrorToSaf -> {
                copyMirrorToSaf(context, round, state, action.path)
                true
            }
            is BridgeAction.ConflictKeepMirrorSaveSafCopy -> {
                resolveConflict(context, round, state, action.path)
                true
            }
            is BridgeAction.DeleteMirror -> {
                val file = mirrorFileFor(action.path)
                checkNoSymlinkAncestors(action.path)
                if (file.exists() && (file.isDirectory || !file.delete())) {
                    throw BridgeAbort("delete_mirror_failed:${action.path}")
                }
                state.remove(action.path) != null
            }
            is BridgeAction.DeleteSaf -> {
                val node = round.safNodes[action.path]
                if (node != null) {
                    if (!DocumentsContract.deleteDocument(context.contentResolver, node.uri)) {
                        throw BridgeAbort("delete_saf_failed:${action.path}")
                    }
                    round.safNodes.remove(action.path)
                }
                state.remove(action.path) != null
            }
            is BridgeAction.MkdirMirror -> {
                checkNoSymlinkAncestors(action.path)
                val dir = mirrorFileFor(action.path)
                if (dir.exists() && !dir.isDirectory) {
                    throw BridgeAbort("mkdir_mirror_blocked:${action.path}")
                }
                if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                    throw BridgeAbort("mkdir_mirror_failed:${action.path}")
                }
                recordDirMarker(state, action.path)
            }
            is BridgeAction.MkdirSaf -> {
                ensureSafDir(context, round, action.path)
                recordDirMarker(state, action.path)
            }
            is BridgeAction.RemoveDirMirror -> {
                val dir = mirrorFileFor(action.path)
                // File.delete() on a directory only succeeds when
                // empty, which is exactly the guard we want.
                if (dir.exists() && (!dir.isDirectory || !dir.delete())) {
                    throw BridgeAbort("remove_dir_mirror_failed:${action.path}")
                }
                state.remove(action.path) != null
            }
            is BridgeAction.RemoveDirSaf -> {
                val node = round.safNodes[action.path]
                if (node != null) {
                    // Some providers delete directories recursively,
                    // so re-verify emptiness at execution time.
                    if (safDirHasChildren(context, node.docId)) {
                        throw BridgeAbort("remove_dir_saf_not_empty:${action.path}")
                    }
                    if (!DocumentsContract.deleteDocument(context.contentResolver, node.uri)) {
                        throw BridgeAbort("remove_dir_saf_failed:${action.path}")
                    }
                    round.safNodes.remove(action.path)
                }
                state.remove(action.path) != null
            }
            is BridgeAction.AdoptState -> {
                if (action.hash.isEmpty()) {
                    recordDirMarker(state, action.path)
                } else {
                    val saf = round.safEntries[action.path]
                    val mirror = round.mirrorEntries[action.path]
                    if (saf == null || mirror == null) {
                        false
                    } else {
                        state[action.path] = BridgeStateEntry(
                            hash = action.hash,
                            safSize = saf.size,
                            safModifiedMs = saf.modifiedMs,
                            mirrorSize = mirror.size,
                            mirrorModifiedMs = mirror.modifiedMs
                        )
                        true
                    }
                }
            }
            is BridgeAction.ForgetState -> state.remove(action.path) != null
        }
    }

    private fun recordDirMarker(
        state: MutableMap<String, BridgeStateEntry>,
        path: String
    ): Boolean {
        val existing = state[path]
        if (existing != null && existing.hash.isEmpty()) return false
        state[path] = BridgeStateEntry("", 0, 0, 0, 0)
        return true
    }

    // ------------------------------------------------------------------
    // Copies
    // ------------------------------------------------------------------

    private fun copySafToMirror(
        context: Context,
        round: Round,
        state: MutableMap<String, BridgeStateEntry>,
        path: String
    ) {
        val node = round.safNodes[path] ?: throw BridgeAbort("saf_source_missing:$path")
        val expectedHash = round.safEntries[path]?.hash
        checkNoSymlinkAncestors(path)
        val target = mirrorFileFor(path)
        target.parentFile?.mkdirs()
        if (target.exists() && target.isDirectory) {
            throw BridgeAbort("mirror_target_is_dir:$path")
        }
        val tmpDir = File(mirrorDir, ".sync-tmp").apply { mkdirs() }
        val tmp = File(tmpDir, TEMP_PREFIX + UUID.randomUUID())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = context.contentResolver.openInputStream(node.uri)
                ?: throw BridgeAbort("saf_open_failed:$path")
            input.use { stream ->
                FileOutputStream(tmp).use { out ->
                    copyStream(stream, out, digest)
                    out.fd.sync()
                }
            }
            val hash = digest.digest().toHex()
            if (expectedHash != null && hash != expectedHash) {
                throw BridgeAbort("source_changed_during_copy:$path")
            }
            try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            if (node.modifiedMs > 0) target.setLastModified(node.modifiedMs)
            fsyncDir(target.parentFile)
            state[path] = BridgeStateEntry(
                hash = hash,
                safSize = node.size,
                safModifiedMs = node.modifiedMs,
                mirrorSize = target.length(),
                mirrorModifiedMs = target.lastModified()
            )
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun copyMirrorToSaf(
        context: Context,
        round: Round,
        state: MutableMap<String, BridgeStateEntry>,
        path: String
    ) {
        val source = round.mirrorFiles[path] ?: mirrorFileFor(path)
        if (!source.isFile) throw BridgeAbort("mirror_source_missing:$path")
        val expectedHash = round.mirrorEntries[path]?.hash
        val hash = writeMirrorFileToSaf(context, round, path, source, expectedHash)
        val node = round.safNodes[path]
        state[path] = BridgeStateEntry(
            hash = hash,
            safSize = node?.size ?: source.length(),
            safModifiedMs = node?.modifiedMs ?: 0,
            mirrorSize = source.length(),
            mirrorModifiedMs = source.lastModified()
        )
    }

    /**
     * Stream [source] into the SAF tree at [path] via a temp document
     * + delete + rename. Returns the content hash. Updates
     * [Round.safNodes] for [path].
     */
    private fun writeMirrorFileToSaf(
        context: Context,
        round: Round,
        path: String,
        source: File,
        expectedHash: String?
    ): String {
        val resolver = context.contentResolver
        val parentPath = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val parentDocId = ensureSafDir(context, round, parentPath)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val mime = mimeForName(name)
        val tempName = TEMP_PREFIX + UUID.randomUUID() + "-" + name
        // Create the temp with the target's mime type (and an extension
        // in its name) so providers that enforce name/mime consistency
        // do not mangle the final rename.
        val tempUri = DocumentsContract.createDocument(resolver, parentUri, mime, tempName)
            ?: throw BridgeAbort("saf_create_temp_failed:$path")
        var hash: String
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val out = resolver.openOutputStream(tempUri, "wt")
                ?: throw BridgeAbort("saf_open_temp_failed:$path")
            out.use { stream ->
                FileInputStream(source).use { input -> copyStream(input, stream, digest) }
            }
            hash = digest.digest().toHex()
            if (expectedHash != null && hash != expectedHash) {
                throw BridgeAbort("source_changed_during_copy:$path")
            }
        } catch (e: Exception) {
            try {
                DocumentsContract.deleteDocument(resolver, tempUri)
            } catch (_: Exception) {
            }
            throw e
        }

        // Swap temp into place. Deleting the old target first is
        // required (rename onto an existing name creates a duplicate
        // "name (1)" on common providers); the temp name encodes the
        // target so a crash in this window is recovered next round.
        val existing = round.safNodes[path]
        if (existing != null && !existing.isDirectory) {
            DocumentsContract.deleteDocument(resolver, existing.uri)
            round.safNodes.remove(path)
        }
        val renamedUri = try {
            DocumentsContract.renameDocument(resolver, tempUri, name)
        } catch (_: Exception) {
            null
        }
        if (renamedUri != null) {
            val stat = statSaf(context, renamedUri)
            round.safNodes[path] = SafNode(
                docId = DocumentsContract.getDocumentId(renamedUri),
                uri = renamedUri,
                isDirectory = false,
                size = stat?.first ?: source.length(),
                modifiedMs = stat?.second ?: 0
            )
            return hash
        }

        // Rename unsupported/failed: fall back to writing the target
        // document directly. Not atomic, but the content is already
        // verified in the temp, and the state baseline is only
        // recorded after this succeeds.
        onEvent("saf_unavailable:rename_fallback:$path")
        try {
            val targetUri = DocumentsContract.createDocument(resolver, parentUri, mime, name)
                ?: throw BridgeAbort("saf_create_failed:$path")
            val digest = MessageDigest.getInstance("SHA-256")
            val out = resolver.openOutputStream(targetUri, "wt")
                ?: throw BridgeAbort("saf_open_failed:$path")
            out.use { stream ->
                FileInputStream(source).use { input -> copyStream(input, stream, digest) }
            }
            hash = digest.digest().toHex()
            if (expectedHash != null && hash != expectedHash) {
                throw BridgeAbort("source_changed_during_copy:$path")
            }
            val stat = statSaf(context, targetUri)
            round.safNodes[path] = SafNode(
                docId = DocumentsContract.getDocumentId(targetUri),
                uri = targetUri,
                isDirectory = false,
                size = stat?.first ?: source.length(),
                modifiedMs = stat?.second ?: 0
            )
            return hash
        } finally {
            try {
                DocumentsContract.deleteDocument(resolver, tempUri)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Conflict: preserve the SAF version as a `.conflict-<ts>` copy on
     * BOTH sides (so the engine syncs it to other devices too and the
     * planner sees it as already-consistent), then let the mirror
     * version win the canonical SAF path.
     */
    private fun resolveConflict(
        context: Context,
        round: Round,
        state: MutableMap<String, BridgeStateEntry>,
        path: String
    ) {
        val safNode = round.safNodes[path]
            ?: throw BridgeAbort("conflict_saf_missing:$path")
        val mirrorSource = round.mirrorFiles[path] ?: mirrorFileFor(path)
        if (!mirrorSource.isFile) throw BridgeAbort("conflict_mirror_missing:$path")
        val expectedSafHash = round.safEntries[path]?.hash

        val conflictPath = conflictPathFor(path, round, state)
        val conflictDir = conflictPath.substringBeforeLast('/', "")
        val conflictName = conflictPath.substringAfterLast('/')

        // 1) SAF version -> conflict copy in SAF and in the mirror,
        //    streamed once with a tee.
        val parentDocId = ensureSafDir(context, round, conflictDir)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val conflictUri = DocumentsContract.createDocument(
            context.contentResolver, parentUri, mimeForName(conflictName), conflictName
        ) ?: throw BridgeAbort("conflict_create_failed:$path")
        checkNoSymlinkAncestors(conflictPath)
        val mirrorConflict = mirrorFileFor(conflictPath)
        mirrorConflict.parentFile?.mkdirs()
        val tmpDir = File(mirrorDir, ".sync-tmp").apply { mkdirs() }
        val tmp = File(tmpDir, TEMP_PREFIX + UUID.randomUUID())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = context.contentResolver.openInputStream(safNode.uri)
                ?: throw BridgeAbort("saf_open_failed:$path")
            val safOut = context.contentResolver.openOutputStream(conflictUri, "wt")
                ?: throw BridgeAbort("conflict_open_failed:$path")
            input.use { stream ->
                safOut.use { safStream ->
                    FileOutputStream(tmp).use { mirrorStream ->
                        copyStreamTee(stream, safStream, mirrorStream, digest)
                        mirrorStream.fd.sync()
                    }
                }
            }
            val conflictHash = digest.digest().toHex()
            if (expectedSafHash != null && conflictHash != expectedSafHash) {
                throw BridgeAbort("source_changed_during_copy:$path")
            }
            try {
                Files.move(
                    tmp.toPath(), mirrorConflict.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(), mirrorConflict.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            fsyncDir(mirrorConflict.parentFile)
            val stat = statSaf(context, conflictUri)
            round.safNodes[conflictPath] = SafNode(
                docId = DocumentsContract.getDocumentId(conflictUri),
                uri = conflictUri,
                isDirectory = false,
                size = stat?.first ?: mirrorConflict.length(),
                modifiedMs = stat?.second ?: 0
            )
            state[conflictPath] = BridgeStateEntry(
                hash = conflictHash,
                safSize = stat?.first ?: mirrorConflict.length(),
                safModifiedMs = stat?.second ?: 0,
                mirrorSize = mirrorConflict.length(),
                mirrorModifiedMs = mirrorConflict.lastModified()
            )
        } catch (e: Exception) {
            // Do not leave a half-written conflict copy behind; the
            // canonical path is still untouched at this point.
            try {
                DocumentsContract.deleteDocument(context.contentResolver, conflictUri)
            } catch (_: Exception) {
            }
            if (mirrorConflict.exists()) mirrorConflict.delete()
            state.remove(conflictPath)
            round.safNodes.remove(conflictPath)
            throw e
        } finally {
            if (tmp.exists()) tmp.delete()
        }

        // 2) Mirror version wins the canonical path in SAF.
        copyMirrorToSaf(context, round, state, path)
    }

    private fun conflictPathFor(
        path: String,
        round: Round,
        state: Map<String, BridgeStateEntry>
    ): String {
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var candidateName = "$base.conflict-$stamp$ext"
        var suffix = 2
        while (true) {
            val candidate = if (dir.isEmpty()) candidateName else "$dir/$candidateName"
            val taken = round.safNodes.containsKey(candidate) ||
                round.mirrorEntries.containsKey(candidate) ||
                state.containsKey(candidate) ||
                mirrorFileFor(candidate).exists()
            if (!taken) return candidate
            candidateName = "$base.conflict-$stamp-${suffix++}$ext"
        }
    }

    // ------------------------------------------------------------------
    // SAF / mirror helpers
    // ------------------------------------------------------------------

    /** Ensure a SAF directory chain exists; returns its document id. */
    private fun ensureSafDir(context: Context, round: Round, dirPath: String): String {
        if (dirPath.isEmpty()) return DocumentsContract.getTreeDocumentId(treeUri)
        val existing = round.safNodes[dirPath]
        if (existing != null) {
            if (!existing.isDirectory) throw BridgeAbort("saf_dir_blocked:$dirPath")
            return existing.docId
        }
        val parentPath = dirPath.substringBeforeLast('/', "")
        val name = dirPath.substringAfterLast('/')
        val parentDocId = ensureSafDir(context, round, parentPath)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val uri = DocumentsContract.createDocument(
            context.contentResolver,
            parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            name
        ) ?: throw BridgeAbort("mkdir_saf_failed:$dirPath")
        val docId = DocumentsContract.getDocumentId(uri)
        round.safNodes[dirPath] = SafNode(docId, uri, isDirectory = true, size = 0, modifiedMs = 0)
        return docId
    }

    private fun safDirHasChildren(context: Context, docId: String): Boolean {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val cursor = context.contentResolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            null, null, null
        ) ?: return true // cannot prove empty: refuse to delete
        return cursor.use { it.moveToFirst() }
    }

    private fun mirrorFileFor(path: String): File =
        File(mirrorDir, path.replace('/', File.separatorChar))

    private fun checkNoSymlinkAncestors(path: String) {
        val segments = path.split('/')
        var current = mirrorDir
        for (segment in segments.dropLast(1)) {
            current = File(current, segment)
            if (Files.isSymbolicLink(current.toPath())) {
                throw BridgeAbort("mirror_symlink_ancestor:$path")
            }
        }
    }

    private fun mimeForName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty() || ext == name.lowercase(Locale.US)) {
            return "application/octet-stream"
        }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    private fun copyStream(input: InputStream, out: OutputStream, digest: MessageDigest) {
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) {
                digest.update(buffer, 0, read)
                out.write(buffer, 0, read)
            }
        }
        out.flush()
    }

    private fun copyStreamTee(
        input: InputStream,
        outA: OutputStream,
        outB: OutputStream,
        digest: MessageDigest
    ) {
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) {
                digest.update(buffer, 0, read)
                outA.write(buffer, 0, read)
                outB.write(buffer, 0, read)
            }
        }
        outA.flush()
        outB.flush()
    }

    private fun fsyncDir(dir: File?) {
        if (dir == null) return
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Best effort: some filesystems refuse directory fsync.
        }
    }

    // ------------------------------------------------------------------
    // State persistence: filesDir/saf-bridge/<vaultId>.json, atomic.
    // ------------------------------------------------------------------

    private fun stateFile(context: Context): File {
        val safeVaultId = vaultId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifEmpty { "vault" }
        val dir = File(context.filesDir, "saf-bridge").apply { mkdirs() }
        return File(dir, "$safeVaultId.json")
    }

    private fun loadState(context: Context): MutableMap<String, BridgeStateEntry> {
        val file = stateFile(context)
        if (!file.exists()) return mutableMapOf()
        return try {
            val root = JSONObject(file.readText())
            val entries = root.getJSONObject("entries")
            val result = mutableMapOf<String, BridgeStateEntry>()
            val keys = entries.keys()
            while (keys.hasNext()) {
                val path = keys.next()
                val obj = entries.getJSONObject(path)
                result[path] = BridgeStateEntry(
                    hash = obj.getString("hash"),
                    safSize = obj.optLong("safSize", 0),
                    safModifiedMs = obj.optLong("safModifiedMs", 0),
                    mirrorSize = obj.optLong("mirrorSize", 0),
                    mirrorModifiedMs = obj.optLong("mirrorModifiedMs", 0)
                )
            }
            result
        } catch (e: Exception) {
            // Corrupt state: keep it for forensics and start from an
            // empty baseline. Empty baseline is the safe direction —
            // the planner copies/adopts/conflicts but never deletes —
            // whereas guessing at a half-parsed baseline could delete.
            try {
                val backup = File(
                    file.parentFile,
                    file.name + ".corrupt-" + System.currentTimeMillis()
                )
                file.renameTo(backup)
            } catch (_: Exception) {
            }
            onEvent("saf_unavailable:state_reset")
            mutableMapOf()
        }
    }

    private fun saveState(context: Context, state: Map<String, BridgeStateEntry>) {
        val entries = JSONObject()
        for ((path, entry) in state) {
            entries.put(
                path,
                JSONObject()
                    .put("hash", entry.hash)
                    .put("safSize", entry.safSize)
                    .put("safModifiedMs", entry.safModifiedMs)
                    .put("mirrorSize", entry.mirrorSize)
                    .put("mirrorModifiedMs", entry.mirrorModifiedMs)
            )
        }
        val root = JSONObject().put("version", 1).put("entries", entries)
        val file = stateFile(context)
        val tmp = File(file.parentFile, file.name + ".tmp-" + UUID.randomUUID())
        try {
            FileOutputStream(tmp).use { out ->
                out.write(root.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            fsyncDir(file.parentFile)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
