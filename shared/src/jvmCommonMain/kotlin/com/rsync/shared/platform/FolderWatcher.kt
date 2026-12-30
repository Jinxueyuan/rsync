package com.rsync.shared.platform

import com.rsync.shared.nowMillis
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.util.concurrent.TimeUnit

/**
 * Recursive directory watcher with 400ms debounce.
 *
 * Uses java.nio WatchService on Desktop, plus a 1.5s reconcile scan to close
 * mkdir-then-write races and platform-specific event gaps. When WatchService is
 * unavailable (some Android runtimes) it falls back to 500ms polling.
 */
class FolderWatcher(
    private val rootDir: File,
    private val debounceMs: Long = 400,
    private val onChanges: suspend (Set<String>) -> Unit
) {
    private var watchService: WatchService? = null
    private var running = false
    private var thread: Thread? = null
    private val pending = linkedSetOf<String>()
    private var lastEventAt = 0L
    private val pollSnapshot = mutableMapOf<String, Pair<Long, Long>>()

    fun start() {
        if (running) return
        running = true
        rootDir.mkdirs()
        thread = Thread({ runLoop() }, "rsync-folder-watcher").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        try {
            watchService?.close()
        } catch (_: Throwable) {
        }
        thread?.interrupt()
        thread = null
    }

    private fun runLoop() {
        val service = try {
            FileSystems.getDefault().newWatchService().also { registerRecursive(rootDir.toPath(), it) }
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
        var lastReconcile = nowMillis()
        try {
            while (running) {
                val key: WatchKey? = service.poll(100, TimeUnit.MILLISECONDS)
                if (key != null) {
                    val dir = key.watchable() as? Path
                    if (dir != null) {
                        for (event in key.pollEvents()) {
                            val kind = event.kind()
                            if (kind == StandardWatchEventKinds.OVERFLOW) continue
                            val rel = event.context() as? Path ?: continue
                            val child = dir.resolve(rel).toFile()
                            if (child.isDirectory) {
                                if (kind == StandardWatchEventKinds.ENTRY_CREATE) {
                                    try {
                                        registerRecursive(child.toPath(), service)
                                        Files.walk(child.toPath()).use { stream ->
                                            stream.filter { Files.isRegularFile(it) }.forEach { file ->
                                                normalizeRel(file.toFile())?.let { addPending(it) }
                                            }
                                        }
                                    } catch (_: Throwable) {
                                    }
                                }
                                continue
                            }
                            normalizeRel(child)?.let { addPending(it) }
                        }
                        key.reset()
                    }
                }
                val now = nowMillis()
                if (now - lastReconcile >= 1500) {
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
        synchronized(pending) {
            pending.add(path)
            lastEventAt = now
        }
    }

    private fun registerRecursive(dir: Path, service: WatchService) {
        Files.walk(dir).use { stream ->
            stream.filter { Files.isDirectory(it) }.forEach { path ->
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
            if (pending.isEmpty() || now - lastEventAt < debounceMs) return
            toEmit = pending.toSet()
            pending.clear()
        }
        if (toEmit.isNotEmpty()) emit(toEmit)
    }

    private fun pollingLoop() {
        try {
            pollSnapshot.clear()
            collectSnapshot(pollSnapshot)
            while (running) {
                Thread.sleep(500)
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
        rootDir.walkTopDown().forEach { file ->
            if (file.isFile) {
                val rel = file.relativeTo(rootDir).path.replace('\\', '/')
                if (!rel.startsWith(".sync-tmp/") && !rel.startsWith(".rsync-state/")) {
                    out[rel] = file.lastModified() to file.length()
                }
            }
        }
    }

    private fun emit(paths: Set<String>) {
        Thread {
            try {
                runBlocking { onChanges(paths) }
            } catch (_: Throwable) {
            }
        }.apply {
            isDaemon = true
            start()
        }
    }
}
