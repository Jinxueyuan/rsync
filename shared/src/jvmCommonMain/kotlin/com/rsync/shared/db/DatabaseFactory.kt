package com.rsync.shared.db

import java.io.File

fun defaultDatabaseFilePath(): String {
    val home = System.getProperty("user.home") ?: "."
    return File(home, ".rsync/state.db").absolutePath
}
