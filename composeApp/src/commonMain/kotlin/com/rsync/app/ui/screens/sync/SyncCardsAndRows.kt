package com.rsync.app.ui.screens.sync

import com.rsync.app.t
import com.rsync.app.SafFolderPickerButton
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.components.StatusChip
import com.rsync.app.ui.components.Tone
import com.rsync.app.ui.components.formatBytes
import com.rsync.app.ui.components.monoStyle
import com.rsync.app.ui.components.relativeTime
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.app.SyncFileEntry
import com.rsync.shared.app.TrashEntry

/**
 * Android SAF folder binding for the active space: shows the bound
 * tree URI (or that none is bound), the picker, and unbind. Files are
 * kept on both sides when unbinding — only the bridge stops.
 */
@Composable
internal fun SafFolderCard(
    safUri: String?,
    busy: Boolean,
    onPicked: (String) -> Unit,
    onClear: () -> Unit
) {
    AppCard {
        SectionHeader(title = t("saf_folder_title"))
        Spacer(Modifier.height(AppTheme.spacing.sm))
        Text(
            safUri ?: t("saf_folder_none"),
            style = monoStyle(11.sp),
            color = if (safUri != null) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(AppTheme.spacing.xs))
        Text(
            t("saf_folder_note"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(AppTheme.spacing.md))
        Row(
            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SafFolderPickerButton(enabled = !busy, onPicked = onPicked)
            if (safUri != null) {
                TextButton(
                    onClick = onClear,
                    enabled = !busy,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(t("saf_folder_clear"), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

/**
 * One syncing space: name, on/off switch and a status strip along the bottom edge. Tapping the
 * card makes it the active space whose files and events are shown below.
 */
@Composable
internal fun OpenVaultCard(
    name: String,
    statusRaw: String,
    active: Boolean,
    busy: Boolean,
    paused: Boolean,
    onToggle: (Boolean) -> Unit,
    onSelect: () -> Unit
) {
    val colors = AppTheme.colors
    val stopped = statusRaw == "stopped"
    val tone = if (paused) Tone.Warn else statusTone(statusRaw)
    val toneColor = when (tone) {
        Tone.Accent, Tone.Success -> MaterialTheme.colorScheme.primary
        Tone.Warn -> colors.warn
        Tone.Danger -> MaterialTheme.colorScheme.error
        Tone.Info -> MaterialTheme.colorScheme.tertiary
        Tone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val toneContainer = when (tone) {
        Tone.Accent, Tone.Success -> MaterialTheme.colorScheme.primaryContainer
        Tone.Warn -> colors.warnSoft
        Tone.Danger -> MaterialTheme.colorScheme.errorContainer
        Tone.Info -> MaterialTheme.colorScheme.tertiaryContainer
        Tone.Neutral -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    AppCard(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = active, enabled = !busy, role = Role.Tab) { onSelect() }
            .semantics { this.selected = active },
        contentPadding = PaddingValues(
            start = AppTheme.spacing.lg,
            end = AppTheme.spacing.md,
            top = AppTheme.spacing.md,
            bottom = AppTheme.spacing.md
        ),
        borderColor = if (active) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.outlineVariant
        },
        footer = {
            Column {
                Box(Modifier.fillMaxWidth().height(2.dp).background(toneColor))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(toneContainer)
                        .padding(horizontal = AppTheme.spacing.lg, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(toneColor))
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(
                        if (paused) t("sync_paused") else statusLabel(statusRaw),
                        style = MaterialTheme.typography.labelSmall,
                        color = toneColor,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (active) {
                        Text(
                            t("viewing"),
                            style = MaterialTheme.typography.labelSmall,
                            color = toneColor,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Switch(
                checked = !stopped,
                onCheckedChange = onToggle,
                enabled = !busy
            )
        }
    }
}

@Composable
internal fun FilesHeader(
    vaultName: String,
    files: List<SyncFileEntry>,
    busy: Boolean,
    onFullResync: () -> Unit
) {
    val counts = remember(files) { files.count { !it.deleted } to files.count { it.deleted } }
    SectionHeader(
        title = t("files_title"),
        subtitle = "$vaultName · " + t("files_n", counts.first) + " · " + t("trash_n", counts.second),
        action = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.xs)
            ) {
                TextButton(
                    onClick = onFullResync,
                    enabled = !busy
                ) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("full_resync"), style = MaterialTheme.typography.labelMedium)
                }
                StatusChip(
                    text = "${files.size}",
                    tone = Tone.Neutral,
                    leadingIcon = Icons.Rounded.Description
                )
            }
        }
    )
}

@Composable
internal fun FileRow(
    entry: SyncFileEntry,
    onClick: (() -> Unit)? = null
) {
    Column {
        ListItem(
            modifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier,
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = {
                Surface(
                    modifier = Modifier.size(36.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (entry.deleted) Icons.Rounded.History else Icons.Rounded.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            },
            headlineContent = {
                Text(
                    entry.path,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (entry.deleted) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            supportingContent = {
                val updatedLabel = entry.updatedAt.takeIf { it > 0L }?.let { " · ${relativeTime(it)}" }.orEmpty()
                Text(
                    "rev ${entry.revision} · ${formatBytes(entry.sizeBytes)}$updatedLabel",
                    style = monoStyle(11.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            trailingContent = {
                StatusChip(
                    text = if (entry.deleted) t("deleted") else t("synced"),
                    tone = if (entry.deleted) Tone.Danger else Tone.Accent
                )
            }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

/** One recycle-bin entry: decrypted path, deletion time/size, restore actions. */
@Composable
internal fun TrashRow(
    entry: TrashEntry,
    busy: Boolean,
    onRestore: () -> Unit,
    onRenameRestore: () -> Unit
) {
    Column {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = {
                Surface(
                    modifier = Modifier.size(36.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Rounded.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            },
            headlineContent = {
                Text(
                    entry.path ?: t("trash_path_undecryptable"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            supportingContent = {
                Text(
                    t(
                        "trash_deleted_at",
                        relativeTime(entry.deletedAt),
                        formatBytes(entry.ciphertextBytes)
                    ),
                    style = monoStyle(11.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.xs)
                ) {
                    TextButton(onClick = onRenameRestore, enabled = !busy) {
                        Text(t("trash_restore_rename"), style = MaterialTheme.typography.labelMedium)
                    }
                    FilledTonalButton(
                        onClick = onRestore,
                        enabled = !busy,
                        shape = MaterialTheme.shapes.small,
                        contentPadding = PaddingValues(horizontal = AppTheme.spacing.md, vertical = AppTheme.spacing.xs),
                        modifier = Modifier.height(36.dp)
                    ) {
                        Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(AppTheme.spacing.xs))
                        Text(t("trash_restore"), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

