package com.rsync.shared

import android.content.Context

fun initAndroidPlatform(context: Context) {
    AndroidPlatformContext.appContext = context.applicationContext
    // Use the app private files directory for Room databases and default vault roots.
    System.setProperty("user.home", context.applicationContext.filesDir.absolutePath)
}
