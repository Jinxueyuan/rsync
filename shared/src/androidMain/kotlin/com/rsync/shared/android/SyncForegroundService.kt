package com.rsync.shared.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.rsync.shared.app.RsyncController
import com.rsync.shared.app.createAppController
import com.rsync.shared.initAndroidPlatform
import com.rsync.shared.platform.deriveNotificationText
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps background sync alive while the app UI
 * is closed. It owns no sync logic itself: it holds the process-wide
 * controller singleton (the same instance the UI uses), asks it to open
 * every vault that has a stored key, mirrors [com.rsync.shared.app.AppState]
 * into the persistent notification, and forwards notification actions
 * and network-recovery events back to the controller.
 *
 * Platform limits worth knowing:
 * - Android 15+ (API 35) caps `dataSync` foreground services at a
 *   cumulative 6 hours per 24 hours for apps targeting API 35+ (this app
 *   targets 36). When the budget runs out the system calls [onTimeout]
 *   and the service must stop. There is no WorkManager dependency in
 *   this project and we deliberately do not add one for this: sync
 *   degrades to "resumes when the user next opens the app (the
 *   controller refreshes the service on initialize), toggles the
 *   setting, or the device reboots with boot-start enabled", and a
 *   one-off notification tells the user exactly that. Note the budget
 *   also burns while paused-but-running, which is why the platform hook
 *   never *starts* this service while paused (it only leaves an already
 *   running one up so its notification can offer "resume").
 * - Starting a foreground service from the background is restricted
 *   since Android 12; the legitimate entry points here are the settings
 *   UI / app foreground (platform hook) and BOOT_COMPLETED (exempt).
 *   Start attempts that the system refuses are caught and logged in
 *   [start] instead of crashing the caller.
 * - Without the POST_NOTIFICATIONS runtime permission (Android 13+)
 *   the service still runs; its notification is then only visible in
 *   the system's foreground-service task manager. Requesting that
 *   permission is the settings UI's job.
 */
class SyncForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var controller: RsyncController
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNetworkSyncAtMs = 0L

    override fun onCreate() {
        super.onCreate()
        // The service can be the first component of a fresh process
        // (boot / sticky restart), before MainActivity ever ran.
        initAndroidPlatform(applicationContext)
        controller = createAppController()
        createNotificationChannel()
        // Must happen within a few seconds of startForegroundService().
        startForegroundWithNotification()
        registerNetworkCallback()
        scope.launch {
            controller.state
                .map { state ->
                    val (title, body) = deriveNotificationText(state)
                    Triple(title, body, state.syncPaused)
                }
                .distinctUntilChanged()
                .collect { (title, body, paused) ->
                    notificationManager().notify(
                        NOTIFICATION_ID,
                        buildNotification(title, body, paused)
                    )
                }
        }
        ensureBackgroundSync()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The settings mirror is the source of truth for "should this
        // service exist": if background sync was disabled, never stay up
        // (covers a sticky restart racing a disable). Paused is allowed
        // to stay up so the notification can offer "resume".
        if (!AndroidSyncPrefs.read(this).backgroundSyncEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_PAUSE -> controller.setSyncPaused(true)
            ACTION_RESUME -> {
                controller.setSyncPaused(false)
                controller.syncNow()
            }
            ACTION_SYNC_NOW -> controller.syncNow()
            // Plain start (settings toggle, boot, app-open refresh) and
            // the null-intent START_STICKY restart after the system
            // killed us both land here: (re)open stored-key vaults.
            else -> ensureBackgroundSync()
        }
        return START_STICKY
    }

    /**
     * Android 15+ dataSync budget exhausted (see class doc). The system
     * requires stopSelf() promptly; we leave a dismissible notification
     * explaining how sync resumes instead of vanishing silently.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "dataSync foreground-service time budget exhausted (fgsType=$fgsType); stopping")
        val en = Locale.getDefault().language == "en"
        val notice = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(NOTIFICATION_ICON)
            .setContentTitle("rsync")
            .setContentText(
                if (en) {
                    "Background sync paused by the system time limit; open rsync to resume"
                } else {
                    "后台同步已达系统时长上限，打开 rsync 恢复"
                }
            )
            .setContentIntent(launchPendingIntent())
            .setAutoCancel(true)
            .build()
        try {
            notificationManager().notify(TIMEOUT_NOTIFICATION_ID, notice)
        } catch (e: Exception) {
            Log.w(TAG, "failed to post timeout notice", e)
        }
        stopSelf()
    }

    override fun onDestroy() {
        networkCallback?.let { callback ->
            try {
                connectivityManager().unregisterNetworkCallback(callback)
            } catch (e: Exception) {
                Log.w(TAG, "failed to unregister network callback", e)
            }
        }
        networkCallback = null
        scope.cancel()
        // The controller is a process singleton shared with the UI; the
        // service stopping must not close it.
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureBackgroundSync() {
        scope.launch(Dispatchers.IO) {
            try {
                controller.ensureBackgroundSync()
            } catch (e: Exception) {
                // State flow still drives the notification (offline /
                // waiting-for-unlock), so a failure here is not fatal.
                Log.w(TAG, "ensureBackgroundSync failed", e)
            }
        }
    }

    private fun registerNetworkCallback() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Fires once per network (and immediately for networks
                // already up at registration); debounce the burst.
                val now = System.currentTimeMillis()
                if (now - lastNetworkSyncAtMs < NETWORK_SYNC_DEBOUNCE_MS) return
                lastNetworkSyncAtMs = now
                if (!controller.state.value.syncPaused) {
                    controller.syncNow()
                }
            }
        }
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager().registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (e: Exception) {
            Log.w(TAG, "failed to register network callback", e)
        }
    }

    private fun startForegroundWithNotification() {
        val state = controller.state.value
        val (title, body) = deriveNotificationText(state)
        val notification = buildNotification(title, body, state.syncPaused)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // foregroundServiceType is enforced from Android 14; passing
            // it from API 29 (where the typed overload appeared) is
            // harmless and keeps one code path. Must match the manifest
            // declaration (dataSync) plus the FOREGROUND_SERVICE_DATA_SYNC
            // permission.
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(title: String, body: String, paused: Boolean): Notification {
        val en = Locale.getDefault().language == "en"
        val builder = Notification.Builder(this, CHANNEL_ID)
            // TODO: replace with the rsync logo once branding is final;
            // a system icon keeps the notification valid until then.
            .setSmallIcon(NOTIFICATION_ICON)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(launchPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Show immediately instead of the default deferred behavior;
            // this notification is the user's only background-sync UI.
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        if (paused) {
            builder.addAction(
                action(
                    android.R.drawable.ic_media_play,
                    if (en) "Resume" else "继续",
                    ACTION_RESUME,
                    REQUEST_RESUME
                )
            )
        } else {
            builder.addAction(
                action(
                    android.R.drawable.ic_media_pause,
                    if (en) "Pause" else "暂停",
                    ACTION_PAUSE,
                    REQUEST_PAUSE
                )
            )
            builder.addAction(
                action(
                    android.R.drawable.stat_notify_sync,
                    if (en) "Sync now" else "立即同步",
                    ACTION_SYNC_NOW,
                    REQUEST_SYNC_NOW
                )
            )
        }
        return builder.build()
    }

    private fun action(iconRes: Int, label: String, action: String, requestCode: Int): Notification.Action {
        val intent = Intent(this, SyncForegroundService::class.java).setAction(action)
        val pendingIntent = PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(
            Icon.createWithResource(this, iconRes),
            label,
            pendingIntent
        ).build()
    }

    /**
     * Opens the app without depending on the composeApp module's
     * MainActivity class (shared must not depend on the app module).
     */
    private fun launchPendingIntent(): PendingIntent? {
        val intent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } ?: return null
        return PendingIntent.getActivity(
            this,
            REQUEST_LAUNCH,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        val en = Locale.getDefault().language == "en"
        val channel = NotificationChannel(
            CHANNEL_ID,
            if (en) "Background sync" else "后台同步",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = if (en) {
                "Persistent status while background sync is on"
            } else {
                "后台同步开启时的常驻状态"
            }
            setShowBadge(false)
        }
        notificationManager().createNotificationChannel(channel)
    }

    private fun notificationManager(): NotificationManager =
        getSystemService(NotificationManager::class.java)

    private fun connectivityManager(): ConnectivityManager =
        getSystemService(ConnectivityManager::class.java)

    companion object {
        private const val TAG = "SyncForegroundService"
        const val CHANNEL_ID = "rsync_sync"
        const val NOTIFICATION_ID = 1001
        private const val TIMEOUT_NOTIFICATION_ID = 1002
        private const val NOTIFICATION_ICON = android.R.drawable.stat_sys_upload_done
        private const val NETWORK_SYNC_DEBOUNCE_MS = 5_000L

        const val ACTION_PAUSE = "com.rsync.shared.android.action.PAUSE"
        const val ACTION_RESUME = "com.rsync.shared.android.action.RESUME"
        const val ACTION_SYNC_NOW = "com.rsync.shared.android.action.SYNC_NOW"

        private const val REQUEST_LAUNCH = 1
        private const val REQUEST_PAUSE = 2
        private const val REQUEST_RESUME = 3
        private const val REQUEST_SYNC_NOW = 4

        /**
         * Starts the service, swallowing the background-start refusal
         * (ForegroundServiceStartNotAllowedException, an
         * IllegalStateException, on Android 12+) so callers in hooks and
         * receivers never crash; the next legitimate entry point (app
         * open, boot, toggle) retries.
         */
        fun start(context: Context) {
            try {
                context.startForegroundService(
                    Intent(context, SyncForegroundService::class.java)
                )
            } catch (e: IllegalStateException) {
                Log.w(TAG, "foreground service start not allowed right now", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SyncForegroundService::class.java))
        }
    }
}
