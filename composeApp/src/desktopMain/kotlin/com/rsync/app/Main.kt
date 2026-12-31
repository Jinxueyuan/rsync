package com.rsync.app

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState

fun main() = application {
    val state = rememberWindowState(size = DpSize(1180.dp, 780.dp))
    Window(
        onCloseRequest = ::exitApplication,
        title = "rsync",
        state = state
    ) {
        App()
    }
}
