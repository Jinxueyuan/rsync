package com.rsync.app

import android.Manifest
import android.content.Context
import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.os.PersistableBundle
import androidx.compose.ui.platform.ClipEntry
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.theme.AppTheme
import com.rsync.app.ui.components.SectionHeader
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController

/**
 * SAF tree picker. The persistable read/write grant is taken here, at
 * pick time, so the bridge (and the foreground service in a later
 * process) can keep using the tree; without the grant the URI would be
 * useless after this Activity, so a failed grant reports nothing
 * instead of binding an unusable folder.
 */
@Composable
actual fun SafFolderPickerButton(enabled: Boolean, onPicked: (String) -> Unit) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            context.contentResolver.takePersistableUriPermission(uri, flags)
            onPicked(uri.toString())
        } catch (e: SecurityException) {
            Log.w("rsync", "SAF persistable permission failed: ${e.message}")
        }
    }
    OutlinedButton(
        onClick = { launcher.launch(null) },
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.height(44.dp)
    ) {
        Icon(
            Icons.Rounded.FolderOpen,
            contentDescription = null,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(AppTheme.spacing.xs))
        Text(t("saf_pick_folder"), style = MaterialTheme.typography.labelMedium)
    }
}

private fun notificationPermissionGranted(context: Context): Boolean =
    Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

private fun batteryOptimizationExempt(context: Context): Boolean {
    val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        ?: return false
    return power.isIgnoringBatteryOptimizations(context.packageName)
}

/**
 * Background-sync settings: foreground-service + boot opt-ins,
 * notification permission, battery-optimization exemption guidance,
 * and pause/resume + sync-now for the running service. Permission and
 * exemption state are re-read on every ON_RESUME (the user grants them
 * in system UI and comes back).
 */
@Composable
actual fun AndroidBackgroundSyncSection(controller: RsyncController, state: AppState) {
    val context = LocalContext.current
    var notificationsGranted by remember {
        mutableStateOf(notificationPermissionGranted(context))
    }
    var batteryExempt by remember { mutableStateOf(batteryOptimizationExempt(context)) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> notificationsGranted = granted }

    DisposableEffect(context) {
        val activity = context as? ComponentActivity
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsGranted = notificationPermissionGranted(context)
                batteryExempt = batteryOptimizationExempt(context)
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    AppCard {
        SectionHeader(title = t("bg_sync_title"))
        Spacer(Modifier.height(AppTheme.spacing.md))

        SwitchRow(
            title = t("bg_sync_enable"),
            note = t("bg_sync_enable_note"),
            checked = state.backgroundSyncEnabled,
            enabled = true,
            onCheckedChange = { enabled ->
                controller.setBackgroundSyncEnabled(enabled)
                // The FGS notification is how the user sees/controls
                // background sync; ask at the moment they opt in.
                if (enabled && !notificationsGranted &&
                    Build.VERSION.SDK_INT >= 33
                ) {
                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        )
        SwitchRow(
            title = t("bg_boot_start"),
            note = t("bg_boot_start_note"),
            checked = state.bootStartEnabled,
            enabled = state.backgroundSyncEnabled,
            onCheckedChange = { controller.setBootStartEnabled(it) }
        )

        if (Build.VERSION.SDK_INT >= 33) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    Icons.Rounded.Notifications,
                    contentDescription = null,
                    tint = AppTheme.colors.textDim,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(AppTheme.spacing.sm))
                Text(
                    if (notificationsGranted) {
                        t("bg_notification_granted")
                    } else {
                        t("bg_notification_permission")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.textDim,
                    modifier = Modifier.weight(1f)
                )
                if (!notificationsGranted) {
                    TextButton(
                        onClick = {
                            permissionLauncher.launch(
                                Manifest.permission.POST_NOTIFICATIONS
                            )
                        }
                    ) {
                        Text(
                            t("bg_notification_request"),
                            style = MaterialTheme.typography.labelMedium,
                            color = AppTheme.colors.accent
                        )
                    }
                }
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                Icons.Rounded.BatterySaver,
                contentDescription = null,
                tint = AppTheme.colors.textDim,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(AppTheme.spacing.sm))
            Column(Modifier.weight(1f)) {
                Text(
                    t("bg_battery"),
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.textMain
                )
                Text(
                    if (batteryExempt) t("bg_battery_ok") else t("bg_battery_note"),
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.textDim
                )
            }
            if (!batteryExempt) {
                TextButton(
                    onClick = {
                        // Direct exemption request for this package;
                        // some OEM builds refuse it, so fall back to the
                        // battery-optimization settings list.
                        val direct = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + context.packageName)
                        )
                        try {
                            context.startActivity(direct)
                        } catch (_: Exception) {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                )
                            }
                        }
                    }
                ) {
                    Text(
                        t("bg_battery_open"),
                        style = MaterialTheme.typography.labelMedium,
                        color = AppTheme.colors.accent
                    )
                }
            }
        }

        Spacer(Modifier.height(AppTheme.spacing.md))
        Row(
            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
            modifier = Modifier.fillMaxWidth()
        ) {
            OutlinedButton(
                onClick = { controller.setSyncPaused(!state.syncPaused) },
                enabled = state.syncPaused || state.openVaults.isNotEmpty(),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.weight(1f).height(44.dp)
            ) {
                Icon(
                    if (state.syncPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(AppTheme.spacing.xs))
                Text(
                    if (state.syncPaused) t("sync_resume") else t("sync_pause"),
                    style = MaterialTheme.typography.labelMedium
                )
            }
            Button(
                onClick = { controller.syncNow() },
                enabled = !state.syncPaused &&
                    (state.openVaults.isNotEmpty() || state.backgroundSyncEnabled),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.weight(1f).height(44.dp)
            ) {
                Icon(
                    Icons.Rounded.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(AppTheme.spacing.xs))
                Text(t("sync_now"), style = MaterialTheme.typography.labelMedium)
            }
        }

        Spacer(Modifier.height(AppTheme.spacing.md))
        Text(
            t("bg_sync_note"),
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.textDim
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    note: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) AppTheme.colors.textMain else AppTheme.colors.textDim
            )
            Text(
                note,
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.textDim
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
    Spacer(Modifier.height(AppTheme.spacing.sm))
}

actual fun plainTextClipEntry(label: String, text: String, sensitive: Boolean): ClipEntry {
    val clip = ClipData.newPlainText(label, text)
    if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    return ClipEntry(clip)
}
