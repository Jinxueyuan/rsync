package com.rsync.shared.platform

import com.rsync.shared.nowMillis
import com.rsync.shared.sync.SyncPathFilter
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Recursive directory watcher with 400ms debounce.
 *
 * Uses java.nio WatchService on Desktop. A full-tree reconcile scan is
 * only a safety net for lost events, so it runs at low frequency
 * ([reconcileIntervalMs], default 45s) instead of every 1.5s; it is
 * triggered immediately on OVERFLOW (events were dropped), when a
 * watched directory disappears (key invalid), and new directories are
 * walked/registered as soon as they appear. The engine's startup scan
 * covers the initial state, so no reconcile is needed at start.
 * When WatchService is unavailable (some Android runtimes) it falls
 * back to polling the tree every [pollIntervalMs].
 *
 * Change notifications are delivered on a single dedicated thread with
 * path merging: bursts that arrive while [onChanges] is still running
 * are coalesced into one follow-up call with the union of paths,
 * instead of spawning a thread per batch.
 *
 * Directory semantics: creating/renaming-in a directory reports the
 * directory path itself plus the files under it; deleting/moving-out
 * a directory reports the directory path itself (the engine
 * enumerates tracked files under it and deletes them individually).
 * A rename within the root therefore arrives as delete-old-directory
 * + create-new-directory + the files under the new prefix, usually
 * coalesced into one debounced batch, which is what lets the engine
 * detect the rename and preserve fileIds instead of delete + create.
 * Empty directories are reported but not synced (no directory objects
 * in the protocol). Symlinks are never followed or reported: a
 * symlinked directory is not registered/descended and a symlinked
 * file is skipped (the engine enforces the same policy).
 */
class FolderWatcher(
    private val rootDir: File,
    private val debounceMs: Long = 400,
    private val reconcileIntervalMs: Long = 45_000,
    private val pollIntervalMs: Long = 1_000,
    private val onChanges: suspend (Set<String>) -> Unit
) {
    private var watchService: WatchService? = null

    @Volatile
    private var running = false
    private var thread: Thread? = null

    // Counted down once the watch is registered and the reconcile
    // baseline snapshot is taken. start() waits for it: a change made
    // after start() returns but before registration would otherwise be
    // lost for good, because the baseline snapshot (taken after the
    // change) already contains the new state and no later reconcile
    // diff would ever surface it.
    @Volatile
    private var armed = CountDownLatch(1)
    private val pending = linkedSetOf<String>()
    private var firstEventAt = 0L
    private var lastEventAt = 0L
    private val pollSnapshot = mutableMapOf<String, Pair<Long, Long>>()

    // Single-thread emit queue with path merging. queuedPaths accumulates
    // while a delivery is in flight; emitScheduled (guarded by emitLock)
    // ensures at most one drain task is queued/running at a time.
    private var emitExecutor = newEmitExecutor()

    private fun newEmitExecutor() = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rsync-folder-watcher-emit").apply { isDaemon = true }
    }
    private val emitLock = Any()
    private val queuedPaths = linkedSetOf<String>()
    private var emitScheduled = false

    fun start() {
        if (running) return
        running = true
        if (emitExecutor.isShutdown) emitExecutor = newEmitExecutor()
        rootDir.mkdirs()
        armed = CountDownLatch(1)
        thread = Thread({ runLoop() }, "rsync-folder-watcher").apply {
            isDaemon = true
            start()
        }
        // Wait until the watch is armed (see [armed]). Bounded so a
        // pathological tree cannot wedge engine startup; on timeout
        // the watcher still comes up, just with the old race window.
        try {
            armed.await(ARM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun stop() {
        running = false
        armed.countDown()
        try {
            watchService?.close()
        } catch (_: Throwable) {
        }
        thread?.interrupt()
        thread = null
        emitExecutor.shutdownNow()
    }

    private fun runLoop() {
        var usingFileTree = false
        val service = try {
            FileSystems.getDefault().newWatchService().also { svc ->
                val rootPath = rootDir.toPath()
                usingFileTree = tryRegisterFileTree(rootPath, svc)
                if (!usingFileTree) registerRecursive(rootPath, svc)
            }
        } catch (_: Throwable) {
            null
        }
        watchService = service
        if (service == null) {
            pollingLoop()
            return
        }
        val reconcileSnapshot = mutableMapOf<String, Pair<Long, Long>>()
        collectSnapshot(reconcileSnapshot)
        armed.countDown()
        var lastReconcile = nowMillis()
        var reconcileNow = false
        try {
            while (running) {
                val key: WatchKey? = service.poll(100, TimeUnit.MILLISECONDS)
                if (key != null) {
                    val dir = key.watchable() as? Path
                    if (dir != null) {
                        for (event in key.pollEvents()) {
                            val kind = event.kind()
                            if (kind == StandardWatchEventKinds.OVERFLOW) {
                                // Events were dropped; only a full
                                // reconcile can tell what changed.
                                reconcileNow = true
                                continue
                            }
                            val rel = event.context() as? Path ?: continue
                            val child = dir.resolve(rel).toFile()
                            if (Files.isSymbolicLink(child.toPath())) continue
                            if (usingFileTree && hasSymlinkAncestor(child)) continue
                            if (child.isDirectory) {
                                if (kind == StandardWatchEventKinds.ENTRY_CREATE) {
                                    val relDir = normalizeRel(child) ?: continue
                                    if (SyncPathFilter.isIgnoredRelativePath(relDir)) continue
                                    // Report the directory itself as a
                                    // prefix hint (rename detection),
                                    // before the files under it.
                                    addPending(relDir)
                                    try {
                                        if (!usingFileTree) {
                                            registerRecursive(child.toPath(), service)
                                        }
                                        // mkdir-then-write race: files may
                                        // already exist inside before the
                                        // watch was registered.
                                        Files.walk(child.toPath()).use { stream ->
                                            stream.filter {
                                                Files.isRegularFile(it) && !Files.isSymbolicLink(it)
                                            }.forEach { file ->
                                                if (!hasSymlinkAncestor(file.toFile())) {
                                                    normalizeRel(file.toFile())?.let { addPending(it) }
                                                }
                                            }
                                        }
                                    } catch (_: Throwable) {
                                        reconcileNow = true
                                    }
                                }
                                continue
                            }
                            normalizeRel(child)?.let { addPending(it) }
                        }
                        if (!key.reset()) {
                            // Watched directory deleted/inaccessible:
                            // reconcile to surface the deletions.
                            reconcileNow = true
                        }
                    }
                }
                val now = nowMillis()
                if (reconcileNow || now - lastReconcile >= reconcileIntervalMs) {
                    reconcileNow = false
                    lastReconcile = now
                    val next = mutableMapOf<String, Pair<Long, Long>>()
                    collectSnapshot(next)
                    for ((path, meta) in next) {
                        if (reconcileSnapshot[path] != meta) addPending(path, now)
                    }
                    for (path in reconcileSnapshot.keys) {
                        if (!next.containsKey(path)) addPending(path, now)
                    }
                    reconcileSnapshot.clear()
                    reconcileSnapshot.putAll(next)
                }
                flushIfDue()
            }
        } catch (_: ClosedWatchServiceException) {
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
            if (running) pollingLoop()
        }
    }

    private fun normalizeRel(file: File): String? {
        return try {
            file.relativeTo(rootDir).path.replace('\\', '/')
        } catch (_: Throwable) {
            null
        }
    }

    private fun addPending(path: String, now: Long = nowMillis()) {
        if (SyncPathFilter.isIgnoredRelativePath(path)) return
        synchronized(pending) {
            if (pending.isEmpty()) firstEventAt = now
            pending.add(path)
            lastEventAt = now
        }
    }

    /**
     * On Windows, registers a single subtree watch on [rootPath] via
     * `ExtendedWatchEventModifier.FILE_TREE` so subdirectories do not hold
     * open OS handles that block renaming or moving folders in the vault.
     * Loaded reflectively because `jvmCommonMain` also compiles against
     * Android where `com.sun.nio.file` is absent.
     */
    private fun tryRegisterFileTree(rootPath: Path, service: WatchService): Boolean {
        val os = System.getProperty("os.name").orEmpty()
        if (!os.startsWith("Windows", ignoreCase = true)) return false
        return try {
            val cls = Class.forName("com.sun.nio.file.ExtendedWatchEventModifier")
            val modifier = cls.getField("FILE_TREE").get(null) as? WatchEvent.Modifier
                ?: return false
            rootPath.register(
                service,
                arrayOf(
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE
                ),
                modifier
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasSymlinkAncestor(file: File): Boolean {
        val rootPath = rootDir.toPath()
        var current: Path? = file.toPath().parent
        while (current != null && current != rootPath) {
            if (Files.isSymbolicLink(current)) return true
            current = current.parent
        }
        return false
    }

    private fun registerRecursive(dir: Path, service: WatchService) {
        val rootPath = rootDir.toPath()
        Files.walk(dir).use { stream ->
            stream.filter { path ->
                Files.isDirectory(path) && !Files.isSymbolicLink(path) && (
                    path == rootPath ||
                        normalizeRel(path.toFile())?.let { !SyncPathFilter.isIgnoredRelativePath(it) } == true
                    )
            }.forEach { path ->
                path.register(
                    service,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE
                )
            }
        }
    }

    private fun flushIfDue() {
        val now = nowMillis()
        val toEmit: Set<String>
        synchronized(pending) {
            if (pending.isEmpty()) return
            // Debounce quiet period, but cap the wait so a continuously
            // written file still syncs periodically.
            val quiet = now - lastEventAt >= debounceMs
            val maxWaitExceeded = now - firstEventAt >= MAX_DEBOUNCE_WAIT_MS
            if (!quiet && !maxWaitExceeded) return
            toEmit = pending.toSet()
            pending.clear()
        }
        if (toEmit.isNotEmpty()) emit(toEmit)
    }

    private fun pollingLoop() {
        try {
            pollSnapshot.clear()
            collectSnapshot(pollSnapshot)
            armed.countDown()
            while (running) {
                Thread.sleep(pollIntervalMs)
                val next = mutableMapOf<String, Pair<Long, Long>>()
                collectSnapshot(next)
                val changed = mutableSetOf<String>()
                for ((path, meta) in next) {
                    if (pollSnapshot[path] != meta) changed.add(path)
                }
                for (path in pollSnapshot.keys) {
                    if (!next.containsKey(path)) changed.add(path)
                }
                pollSnapshot.clear()
                pollSnapshot.putAll(next)
                if (changed.isNotEmpty()) emit(changed)
            }
        } catch (_: InterruptedException) {
        }
    }

    private fun collectSnapshot(out: MutableMap<String, Pair<Long, Long>>) {
        if (!rootDir.exists()) return
        rootDir.walkTopDown()
            .onEnter { dir ->
                dir == rootDir || (
                    !Files.isSymbolicLink(dir.toPath()) &&
                        normalizeRel(dir)?.let { !SyncPathFilter.isIgnoredRelativePath(it) } == true
                    )
            }
            .forEach { file ->
            if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                val rel = file.relativeTo(rootDir).path.replace('\\', '/')
                if (!SyncPathFilter.isIgnoredRelativePath(rel)) {
                    out[rel] = file.lastModified() to file.length()
                }
            }
        }
    }

    /**
     * Queues [paths] for delivery on the single emit thread. Paths that
     * arrive while a delivery is running are merged into the next batch.
     */
    private fun emit(paths: Set<String>) {
        synchronized(emitLock) {
            queuedPaths.addAll(paths)
            if (emitScheduled) return
            emitScheduled = true
        }
        try {
            emitExecutor.execute { drainEmitQueue() }
        } catch (_: Throwable) {
            // Executor shut down (stop() raced us): drop the batch; the
            // next engine start rescans the tree.
            synchronized(emitLock) {
                emitScheduled = false
                queuedPaths.clear()
            }
        }
    }

    private fun drainEmitQueue() {
        while (true) {
            val batch: Set<String>
            synchronized(emitLock) {
                if (queuedPaths.isEmpty()) {
                    emitScheduled = false
                    return
                }
                batch = queuedPaths.toSet()
                queuedPaths.clear()
            }
            try {
                runBlocking { onChanges(batch) }
            } catch (_: Throwable) {
            }
        }
    }

    private companion object {
        const val MAX_DEBOUNCE_WAIT_MS = 5_000L
        const val ARM_TIMEOUT_MS = 10_000L
    }
}
