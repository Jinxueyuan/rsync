package com.rsync.app.ui.screens.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.LocalShowSnackbar
import com.rsync.app.plainTextClipEntry
import com.rsync.app.t
import com.rsync.app.ui.components.StatusChip
import com.rsync.app.ui.components.Tone
import com.rsync.app.ui.components.formatBytes
import com.rsync.app.ui.components.monoStyle
import com.rsync.app.ui.components.relativeTime
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.app.SyncFileEntry
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Material 3 detail dialog for inspecting a synced file's metadata and copying its path or ID. */
@Composable
internal fun FileDetailDialog(
    entry: SyncFileEntry,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val showSnackbar = LocalShowSnackbar.current
    val copiedText = t("copied")
    var copiedPath by remember(entry.fileId) { mutableStateOf(false) }
    var copiedId by remember(entry.fileId) { mutableStateOf(false) }

    LaunchedEffect(copiedPath) {
        if (copiedPath) {
            delay(1800L)
            copiedPath = false
        }
    }
    LaunchedEffect(copiedId) {
        if (copiedId) {
            delay(1800L)
            copiedId = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                if (entry.deleted) Icons.Rounded.History else Icons.Rounded.Description,
                contentDescription = null,
                tint = if (entry.deleted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(
                t("file_details_title"),
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)
            ) {
                Text(
                    t("file_path_label"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    SelectionContainer {
                        Text(
                            entry.path,
                            style = monoStyle(12.sp),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(AppTheme.spacing.sm)
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                DetailMetaRow(
                    label = t("file_status_label"),
                    trailing = {
                        StatusChip(
                            text = if (entry.deleted) t("deleted") else t("synced"),
                            tone = if (entry.deleted) Tone.Danger else Tone.Accent
                        )
                    }
                )
                DetailMetaRow(
                    label = t("file_size_label"),
                    value = formatBytes(entry.sizeBytes)
                )
                DetailMetaRow(
                    label = t("file_revision_label"),
                    value = "rev ${entry.revision}"
                )
                DetailMetaRow(
                    label = t("file_updated_label"),
                    value = relativeTime(entry.updatedAt.takeIf { it > 0L })
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        t("file_id_label"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            entry.fileId,
                            style = monoStyle(11.sp),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.width(150.dp)
                        )
                        IconButton(
                            onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(
                                        plainTextClipEntry("file_id", entry.fileId)
                                    )
                                    copiedId = true
                                    showSnackbar(copiedText)
                                }
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                if (copiedId) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                contentDescription = t("copy"),
                                modifier = Modifier.size(16.dp),
                                tint = if (copiedId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
            }
        },
        confirmButton = {
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        clipboard.setClipEntry(
                            plainTextClipEntry("file_path", entry.path)
                        )
                        copiedPath = true
                        showSnackbar(copiedText)
                    }
                },
                shape = MaterialTheme.shapes.small
            ) {
                Icon(
                    if (copiedPath) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(AppTheme.spacing.xs))
                Text(if (copiedPath) t("copied") else t("copy_path"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(t("close"))
            }
        }
    )
}

@Composable
private fun DetailMetaRow(
    label: String,
    value: String? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (trailing != null) {
            trailing()
        } else if (value != null) {
            Text(
                value,
                style = monoStyle(12.sp),
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
