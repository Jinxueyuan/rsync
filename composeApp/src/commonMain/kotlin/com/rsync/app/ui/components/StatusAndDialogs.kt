package com.rsync.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rsync.app.ui.theme.AppTheme

/** Semantic tone shared by chips, banners and status dots. */
enum class Tone { Accent, Success, Warn, Danger, Info, Neutral }

@Composable
private fun Tone.content(): Color = when (this) {
    Tone.Accent -> MaterialTheme.colorScheme.onPrimaryContainer
    Tone.Success -> AppTheme.colors.success
    Tone.Warn -> AppTheme.colors.warn
    Tone.Danger -> MaterialTheme.colorScheme.onErrorContainer
    Tone.Info -> MaterialTheme.colorScheme.onTertiaryContainer
    Tone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun Tone.container(): Color = when (this) {
    Tone.Accent -> MaterialTheme.colorScheme.primaryContainer
    Tone.Success -> AppTheme.colors.successSoft
    Tone.Warn -> AppTheme.colors.warnSoft
    Tone.Danger -> MaterialTheme.colorScheme.errorContainer
    Tone.Info -> MaterialTheme.colorScheme.tertiaryContainer
    Tone.Neutral -> MaterialTheme.colorScheme.surfaceContainerHigh
}

/** Material 3 tonal status chip (8dp small shape). */
@Composable
fun StatusChip(
    text: String,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.Neutral,
    leadingIcon: ImageVector? = null
) {
    val fg = tone.content()
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = tone.container(),
        contentColor = fg
    ) {
        Row(
            modifier = Modifier.padding(horizontal = AppTheme.spacing.sm, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (leadingIcon != null) {
                Icon(leadingIcon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(AppTheme.spacing.xs))
            }
            Text(
                text,
                style = MaterialTheme.typography.labelSmall,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Storage meter with an animated stacked bar: current / history / reclaiming segments plus a
 * usage percentage, so quota pressure is readable at a glance.
 */
@Composable
fun UsageMeter(
    usedBytes: Long,
    quotaBytes: Long,
    currentBytes: Long,
    historyBytes: Long,
    reclaimingBytes: Long,
    labels: Triple<String, String, String>,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val colors = AppTheme.colors
    val quota = quotaBytes.coerceAtLeast(1L).toFloat()
    val usedFraction = (usedBytes.toFloat() / quota).coerceIn(0f, 1f)
    val animatedUsed by animateFloatAsState(
        targetValue = usedFraction,
        animationSpec = tween(AppTheme.motion.slow, easing = FastOutSlowInEasing),
        label = "usedFraction"
    )
    val tone = when {
        usedFraction >= 0.95f -> scheme.error
        usedFraction >= 0.80f -> colors.warn
        else -> scheme.primary
    }
    val currentFraction by animateFloatAsState(
        targetValue = (currentBytes.toFloat() / quota).coerceIn(0f, 1f),
        animationSpec = tween(AppTheme.motion.slow, easing = FastOutSlowInEasing),
        label = "currentFraction"
    )
    val historyFraction by animateFloatAsState(
        targetValue = (historyBytes.toFloat() / quota).coerceIn(0f, 1f),
        animationSpec = tween(AppTheme.motion.slow, easing = FastOutSlowInEasing),
        label = "historyFraction"
    )
    val reclaimFraction by animateFloatAsState(
        targetValue = (reclaimingBytes.toFloat() / quota).coerceIn(0f, 1f),
        animationSpec = tween(AppTheme.motion.slow, easing = FastOutSlowInEasing),
        label = "reclaimFraction"
    )

    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${(usedFraction * 100).toInt()}%",
                style = MaterialTheme.typography.headlineSmall,
                color = tone
            )
            Spacer(Modifier.width(AppTheme.spacing.sm))
            Text(
                "${formatBytes(usedBytes)} / ${formatBytes(quotaBytes)}",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(AppTheme.spacing.md))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(CircleShape)
                .background(scheme.surfaceContainerHighest)
                .border(1.dp, scheme.outlineVariant, CircleShape)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animatedUsed)
                    .height(10.dp)
                    .clip(CircleShape)
            ) {
                Row(Modifier.fillMaxWidth()) {
                    if (currentFraction > 0f) {
                        Box(Modifier.weight(currentFraction).height(10.dp).background(scheme.primary))
                    }
                    if (historyFraction > 0f) {
                        Box(Modifier.weight(historyFraction).height(10.dp).background(scheme.tertiary))
                    }
                    if (reclaimFraction > 0f) {
                        Box(Modifier.weight(reclaimFraction).height(10.dp).background(colors.warn))
                    }
                }
            }
        }
        Spacer(Modifier.height(AppTheme.spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)) {
            LegendDot(scheme.primary, "${labels.first} ${formatBytes(currentBytes)}")
            LegendDot(scheme.tertiary, "${labels.second} ${formatBytes(historyBytes)}")
            LegendDot(colors.warn, "${labels.third} ${formatBytes(reclaimingBytes)}")
        }
    }
}

@Composable
private fun LegendDot(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(AppTheme.spacing.xs))
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

/** Material 3 error banner card using errorContainer / onErrorContainer roles. */
@Composable
fun ErrorBanner(
    message: String?,
    onDismiss: () -> Unit,
    dismissLabel: String,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    AnimatedVisibility(
        visible = message != null,
        enter = fadeIn(tween(AppTheme.motion.fast)) + expandVertically(tween(AppTheme.motion.normal)),
        exit = fadeOut(tween(AppTheme.motion.fast)) + shrinkVertically(tween(AppTheme.motion.normal))
    ) {
        Card(
            modifier = modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(
                containerColor = scheme.errorContainer,
                contentColor = scheme.onErrorContainer
            ),
            border = BorderStroke(1.dp, scheme.error.copy(alpha = 0.35f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppTheme.spacing.md, vertical = AppTheme.spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = scheme.error,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(AppTheme.spacing.sm))
                Text(
                    message.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                TextButton(onClick = onDismiss) {
                    Text(dismissLabel, style = MaterialTheme.typography.labelMedium, color = scheme.error)
                }
            }
        }
    }
}

/**
 * Material 3 confirmation dialog for destructive actions with an error-toned
 * primary button and a neutral text dismiss button.
 */
@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    dismissLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = scheme.surfaceContainerHigh,
        titleContentColor = scheme.onSurface,
        textContentColor = scheme.onSurfaceVariant,
        title = { Text(title, style = MaterialTheme.typography.headlineSmall) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = scheme.error,
                    contentColor = scheme.onError
                )
            ) {
                Text(confirmLabel, style = MaterialTheme.typography.labelLarge)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(dismissLabel, style = MaterialTheme.typography.labelLarge)
            }
        }
    )
}
