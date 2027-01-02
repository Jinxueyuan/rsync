package com.rsync.app.ui.screens.vaults

import com.rsync.app.t
import com.rsync.app.plainTextClipEntry
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.components.monoStyle
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.app.PendingRecoveryKey
import kotlinx.coroutines.launch

/**
 * Blocking confirmation dialog displaying a newly generated recovery key.
 * Forces explicit user acknowledgement before clearing it from state.
 */
@Composable
internal fun RecoveryKeyDialog(
    pending: PendingRecoveryKey,
    onAcknowledge: (vaultId: String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var saved by remember(pending.vaultId, pending.displayKey) { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    var copied by remember(pending.vaultId) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { /* must acknowledge explicitly */ },
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(t("recovery_key_title"), style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)) {
                Text(t("recovery_key_note"), style = MaterialTheme.typography.bodyMedium)
                if (!pending.enrolled) {
                    Text(
                        t("recovery_not_enrolled"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest
                ) {
                    Text(
                        pending.displayKey,
                        style = monoStyle(14.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(AppTheme.spacing.md)
                    )
                }
                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(
                                plainTextClipEntry("recovery_key", pending.displayKey, sensitive = true)
                            )
                            copied = true
                        }
                    },
                    shape = MaterialTheme.shapes.small
                ) {
                    Icon(
                        if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(if (copied) t("copied") else t("copy"))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = saved, onCheckedChange = { saved = it })
                    Text(t("recovery_saved_confirm"), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onAcknowledge(pending.vaultId) },
                enabled = saved || !pending.enrolled
            ) { Text(t("confirm")) }
        }
    )
}
