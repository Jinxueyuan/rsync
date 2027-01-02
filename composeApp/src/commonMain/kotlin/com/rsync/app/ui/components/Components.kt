package com.rsync.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

/**
 * Material 3 OutlinedCard backed by `surfaceContainerLow` and `outlineVariant`.
 */
@Composable
fun AppCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(AppTheme.spacing.lg),
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    OutlinedCard(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.outlinedCardColors(
            containerColor = containerColor,
            contentColor = MaterialTheme.colorScheme.onSurface
        ),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column {
            Column(modifier = Modifier.padding(contentPadding), content = content)
            if (footer != null) footer()
        }
    }
}

/** Section title with optional subtitle and trailing action slot. */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    action: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (action != null) {
            Spacer(Modifier.width(AppTheme.spacing.sm))
            action()
        }
    }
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

/** Empty state with iconography, an explanation and a concrete next action. */
@Composable
fun EmptyStateView(
    icon: ImageVector,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(vertical = AppTheme.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)
    ) {
        Surface(
            modifier = Modifier.size(56.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(26.dp)
                )
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = AppTheme.spacing.lg),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

/** Material 3 OutlinedTextField with consistent shape and M3 color roles. */
@Composable
fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    leadingIcon: ImageVector? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default
) {
    val scheme = MaterialTheme.colorScheme
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        singleLine = singleLine,
        label = { Text(label, style = MaterialTheme.typography.bodySmall) },
        leadingIcon = leadingIcon?.let { { Icon(it, contentDescription = null, modifier = Modifier.size(18.dp)) } },
        trailingIcon = trailingIcon,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        shape = MaterialTheme.shapes.small,
        textStyle = MaterialTheme.typography.bodyMedium,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = scheme.primary,
            unfocusedBorderColor = scheme.outline,
            disabledBorderColor = scheme.outlineVariant,
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = scheme.surfaceContainerLowest,
            disabledContainerColor = scheme.surfaceContainerLowest,
            focusedLabelColor = scheme.primary,
            unfocusedLabelColor = scheme.onSurfaceVariant,
            cursorColor = scheme.primary,
            focusedTextColor = scheme.onSurface,
            unfocusedTextColor = scheme.onSurface
        )
    )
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

/** Shimmering placeholder block used while content loads. */
@Composable
fun SkeletonBlock(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(8.dp)
) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmerProgress"
    )
    val base = MaterialTheme.colorScheme.surfaceContainerHigh
    val highlight = MaterialTheme.colorScheme.surfaceContainerHighest
    Box(
        modifier = modifier
            .clip(shape)
            .background(
                Brush.horizontalGradient(
                    colors = listOf(base, highlight, base),
                    startX = -200f + progress * 400f,
                    endX = 200f + progress * 400f
                )
            )
    )
}

/** Loading screen with a progress ring and a skeleton preview of the upcoming layout. */
@Composable
fun LoadingScreen(message: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().padding(AppTheme.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)
    ) {
        CircularProgressIndicator(
            strokeWidth = 3.dp,
            modifier = Modifier.size(34.dp)
        )
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)
        ) {
            repeat(3) {
                SkeletonBlock(Modifier.fillMaxWidth().height(72.dp), MaterialTheme.shapes.medium)
            }
        }
    }
}

/**
 * Tints the background while hovered on desktop; a no-op on touch platforms.
 */
@Composable
fun Modifier.hoverBackground(shape: Shape): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    return this
        .hoverable(interactionSource)
        .background(
            if (hovered) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
            shape
        )
}

/** Human readable byte size. */
fun formatBytes(bytes: Long): String {
    val kb = 1024L
    val mb = kb * 1024
    val gb = mb * 1024
    return when {
        bytes >= gb -> "${bytes / gb}.${(bytes % gb) * 10 / gb} GB"
        bytes >= mb -> "${bytes / mb}.${(bytes % mb) * 10 / mb} MB"
        bytes >= kb -> "${bytes / kb}.${(bytes % kb) * 10 / kb} KB"
        else -> "$bytes B"
    }
}

/** Monospace text style for identifiers, paths and keys. */
@Composable
fun monoStyle(size: TextUnit = 12.sp) = MaterialTheme.typography.bodySmall.copy(
    fontFamily = FontFamily.Monospace,
    fontSize = size,
    fontWeight = FontWeight.Normal
)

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

/** Brand mark: primary tile with a sync glyph, used on the auth screen and navigation drawer. */
@Composable
fun BrandMark(size: Dp = 44.dp, iconSize: Dp = 24.dp) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(size / 3))
            .background(
                Brush.linearGradient(
                    listOf(scheme.primary, scheme.primary.copy(alpha = 0.78f))
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            Icons.Rounded.CloudSync,
            contentDescription = null,
            tint = scheme.onPrimary,
            modifier = Modifier.size(iconSize)
        )
    }
}

/** Relative timestamp such as "5 min ago", falling back to a dash for unknown values. */
@Composable
fun relativeTime(epochMillis: Long?): String {
    if (epochMillis == null || epochMillis <= 0L) return "—"
    val delta = (com.rsync.shared.nowMillis() - epochMillis).coerceAtLeast(0L)
    val minutes = delta / 60_000L
    val hours = minutes / 60L
    val days = hours / 24L
    return when {
        minutes < 1 -> com.rsync.app.t("time_just_now")
        minutes < 60 -> com.rsync.app.t("time_minutes_ago", minutes)
        hours < 24 -> com.rsync.app.t("time_hours_ago", hours)
        else -> com.rsync.app.t("time_days_ago", days)
    }
}
