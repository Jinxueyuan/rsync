package com.rsync.app

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.rsync.shared.app.createAppController
import java.awt.Dimension
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/**
 * Desktop entry point: single-instance file lock, and graceful shutdown
 * (stop engines / close controller) before the process exits.
 */
fun main() {
    val lock = acquireSingleInstanceLock()
    if (lock == null) {
        System.err.println("rsync 已在运行，已退出本次启动。")
        return
    }
    val controller = createAppController()
    try {
        application {
            val state = rememberWindowState(size = DpSize(1180.dp, 780.dp))
            Window(
                onCloseRequest = {
                    controller.close()
                    exitApplication()
                },
                title = "rsync",
                state = state
            ) {
                // Keep the rail + content layout usable; below this the
                // cards and forms would clip instead of reflowing.
                window.minimumSize = Dimension(760, 560)
                App(controller)
            }
        }
    } finally {
        // Idempotent; also covers application() throwing before the
        // window close handler ever ran.
        controller.close()
        runCatching { lock.release() }
        runCatching { lock.channel().close() }
    }
}

/**
 * Returns the held lock, or null if another instance already holds it.
 * If the lock file cannot be created at all (unwritable home), returns a
 * lock on a temp file so the app still starts rather than refusing to run.
 */
private fun acquireSingleInstanceLock(): FileLock? {
    val home = System.getProperty("user.home") ?: "."
    val dir = File(home, ".rsync")
    val file = try {
        dir.mkdirs()
        File(dir, "rsync.lock")
    } catch (_: Exception) {
        File.createTempFile("rsync", ".lock")
    }
    return try {
        val channel = RandomAccessFile(file, "rw").channel
        channel.tryLock() ?: run {
            channel.close()
            null
        }
    } catch (_: OverlappingFileLockException) {
        null
    } catch (_: Exception) {
        // Locking unsupported on this filesystem: fail open with a warning
        // instead of blocking startup, using a temp-file lock as a token.
        System.err.println("警告：无法创建单实例锁，继续启动。")
        val tmp = File.createTempFile("rsync-fallback", ".lock")
        RandomAccessFile(tmp, "rw").channel.tryLock()
    }
}
