package com.rsync.app.ui.screens.sessions

import com.rsync.app.t
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rsync.app.ui.components.AppCard
import com.rsync.app.ui.theme.AppTheme
import com.rsync.app.ui.components.ConfirmDialog
import com.rsync.app.ui.components.EmptyStateView
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.components.StatusChip
import com.rsync.app.ui.components.Tone
import com.rsync.app.ui.components.monoStyle
import com.rsync.app.ui.components.relativeTime
import com.rsync.shared.app.AppState
import com.rsync.shared.app.RsyncController
import com.rsync.shared.protocol.SessionDto
import kotlinx.coroutines.launch

/** Device session management with guarded revocation. */
@Composable
fun SessionsScreen(controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { controller.loadSessions(silent = true) }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)) {
        SectionHeader(
            title = t("sessions_title"),
            subtitle = t("current_account", state.email),
            action = {
                TextButton(onClick = { scope.launch { controller.loadSessions() } }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp), tint = AppTheme.colors.accent)
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("refresh"), style = MaterialTheme.typography.labelMedium, color = AppTheme.colors.accent)
                }
            }
        )
        if (state.sessions.isEmpty()) {
            AppCard {
                EmptyStateView(
                    icon = Icons.Rounded.Devices,
                    title = t("sessions_title"),
                    message = t("no_sessions")
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)) {
                items(state.sessions, key = { it.id }) { session ->
                    SessionRow(session, controller, state)
                }
            }
        }
    }
}

@Composable
private fun SessionRow(session: SessionDto, controller: RsyncController, state: AppState) {
    val scope = rememberCoroutineScope()
    var confirmRevoke by remember(session.id) { mutableStateOf(false) }

    if (confirmRevoke) {
        ConfirmDialog(
            title = t("confirm_revoke_title"),
            message = t("confirm_revoke_message", session.deviceName),
            confirmLabel = t("revoke"),
            dismissLabel = t("cancel"),
            onConfirm = {
                confirmRevoke = false
                scope.launch { controller.revokeSession(session.id) }
            },
            onDismiss = { confirmRevoke = false }
        )
    }

    AppCard(contentPadding = PaddingValues(AppTheme.spacing.lg)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(AppTheme.colors.surfaceAlt),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (session.platform.contains("android", ignoreCase = true)) Icons.Rounded.Smartphone else Icons.Rounded.Computer,
                    contentDescription = null,
                    tint = AppTheme.colors.textDim,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(Modifier.width(AppTheme.spacing.md))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        session.deviceName,
                        style = MaterialTheme.typography.titleSmall,
                        color = AppTheme.colors.textMain,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(AppTheme.spacing.sm))
                    StatusChip(session.platform, tone = Tone.Neutral)
                    if (session.isCurrent) {
                        Spacer(Modifier.width(AppTheme.spacing.xs))
                        StatusChip(t("current_device"), tone = Tone.Info)
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    t("session_meta", session.id, relativeTime(session.lastActiveAt)),
                    style = monoStyle(11.sp),
                    color = AppTheme.colors.textFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!session.isCurrent) {
                Spacer(Modifier.width(AppTheme.spacing.sm))
                OutlinedButton(
                    onClick = { confirmRevoke = true },
                    enabled = !state.busy,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.height(40.dp)
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = null, tint = AppTheme.colors.danger, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(AppTheme.spacing.xs))
                    Text(t("revoke"), style = MaterialTheme.typography.labelMedium, color = AppTheme.colors.danger)
                }
            }
        }
    }
}
