package com.rsync.app.ui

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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Semantic tone shared by chips, banners and status dots. */
enum class Tone { Accent, Success, Warn, Danger, Info, Neutral }

@Composable
private fun Tone.content(): Color = when (this) {
    Tone.Accent, Tone.Success -> AppTheme.colors.accent
    Tone.Warn -> AppTheme.colors.warn
    Tone.Danger -> AppTheme.colors.danger
    Tone.Info -> AppTheme.colors.info
    Tone.Neutral -> AppTheme.colors.textDim
}

@Composable
private fun Tone.container(): Color = when (this) {
    Tone.Accent, Tone.Success -> AppTheme.colors.accentSoft
    Tone.Warn -> AppTheme.colors.warnSoft
    Tone.Danger -> AppTheme.colors.dangerSoft
    Tone.Info -> AppTheme.colors.infoSoft
    Tone.Neutral -> AppTheme.colors.surfaceAlt
}

/**
 * Tonal card with a hairline border instead of a drop shadow, keeping light and dark readable.
 */
@Composable
fun AppCard(
    modifier: Modifier = Modifier,
    contentPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.foundation.layout.PaddingValues(AppTheme.spacing.lg),
    borderColor: Color = AppTheme.colors.border,
    containerColor: Color = AppTheme.colors.surface,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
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
                color = AppTheme.colors.textMain,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.textDim,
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

/** Small pill used for statuses and counts. */
@Composable
fun StatusChip(
    text: String,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.Neutral,
    leadingIcon: ImageVector? = null
) {
    val fg = tone.content()
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(tone.container())
            .padding(horizontal = AppTheme.spacing.sm, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, tint = fg, modifier = Modifier.size(13.dp))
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
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(AppTheme.colors.surfaceAlt),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = AppTheme.colors.textDim, modifier = Modifier.size(24.dp))
        }
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = AppTheme.colors.textMain
        )
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.textDim,
            modifier = Modifier.padding(horizontal = AppTheme.spacing.lg),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) { Text(actionLabel, color = AppTheme.colors.accent) }
        }
    }
}

/** Themed text field with an optional leading icon and consistent shape. */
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
            focusedBorderColor = AppTheme.colors.accent,
            unfocusedBorderColor = AppTheme.colors.borderStrong,
            disabledBorderColor = AppTheme.colors.border,
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = AppTheme.colors.surfaceSunken,
            disabledContainerColor = AppTheme.colors.surfaceSunken,
            focusedLabelColor = AppTheme.colors.accent,
            unfocusedLabelColor = AppTheme.colors.textDim,
            cursorColor = AppTheme.colors.accent,
            focusedTextColor = AppTheme.colors.textMain,
            unfocusedTextColor = AppTheme.colors.textMain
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
    val colors = AppTheme.colors
    val quota = quotaBytes.coerceAtLeast(1L).toFloat()
    val usedFraction = (usedBytes.toFloat() / quota).coerceIn(0f, 1f)
    val animatedUsed by animateFloatAsState(
        targetValue = usedFraction,
        animationSpec = tween(AppTheme.motion.slow, easing = FastOutSlowInEasing),
        label = "usedFraction"
    )
    val tone = when {
        usedFraction >= 0.95f -> colors.danger
        usedFraction >= 0.80f -> colors.warn
        else -> colors.accent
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
                color = colors.textDim
            )
        }
        Spacer(Modifier.height(AppTheme.spacing.md))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(CircleShape)
                .background(colors.surfaceSunken)
                .border(1.dp, colors.border, CircleShape)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animatedUsed)
                    .height(10.dp)
                    .clip(CircleShape)
            ) {
                Row(Modifier.fillMaxWidth()) {
                    if (currentFraction > 0f) {
                        Box(Modifier.weight(currentFraction).height(10.dp).background(colors.accent))
                    }
                    if (historyFraction > 0f) {
                        Box(Modifier.weight(historyFraction).height(10.dp).background(colors.info))
                    }
                    if (reclaimFraction > 0f) {
                        Box(Modifier.weight(reclaimFraction).height(10.dp).background(colors.warn))
                    }
                }
            }
        }
        Spacer(Modifier.height(AppTheme.spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.lg)) {
            LegendDot(colors.accent, "${labels.first} ${formatBytes(currentBytes)}")
            LegendDot(colors.info, "${labels.second} ${formatBytes(historyBytes)}")
            LegendDot(colors.warn, "${labels.third} ${formatBytes(reclaimingBytes)}")
        }
    }
}

@Composable
private fun LegendDot(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(AppTheme.spacing.xs))
        Text(text, style = MaterialTheme.typography.labelSmall, color = AppTheme.colors.textDim, maxLines = 1)
    }
}

/** Error banner that animates in and out instead of popping. */
@Composable
fun ErrorBanner(
    message: String?,
    onDismiss: () -> Unit,
    dismissLabel: String,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = message != null,
        enter = fadeIn(tween(AppTheme.motion.fast)) + expandVertically(tween(AppTheme.motion.normal)),
        exit = fadeOut(tween(AppTheme.motion.fast)) + shrinkVertically(tween(AppTheme.motion.normal))
    ) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .background(AppTheme.colors.dangerSoft)
                .border(1.dp, AppTheme.colors.danger.copy(alpha = 0.35f), MaterialTheme.shapes.small)
                .padding(horizontal = AppTheme.spacing.md, vertical = AppTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = AppTheme.colors.danger,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(AppTheme.spacing.sm))
            Text(
                message.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.danger,
                modifier = Modifier.weight(1f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            TextButton(onClick = onDismiss) {
                Text(dismissLabel, style = MaterialTheme.typography.labelMedium, color = AppTheme.colors.danger)
            }
        }
    }
}

/** Shimmering placeholder block used while content loads. */
@Composable
fun SkeletonBlock(
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(8.dp)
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
    val base = AppTheme.colors.surfaceAlt
    val highlight = AppTheme.colors.surfaceSunken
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
            color = AppTheme.colors.accent,
            strokeWidth = 3.dp,
            modifier = Modifier.size(34.dp)
        )
        Text(message, style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.textDim)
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
fun Modifier.hoverBackground(shape: androidx.compose.ui.graphics.Shape): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    return this
        .hoverable(interactionSource)
        .background(if (hovered) AppTheme.colors.surfaceAlt else Color.Transparent, shape)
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
fun monoStyle(size: androidx.compose.ui.unit.TextUnit = 12.sp) = MaterialTheme.typography.bodySmall.copy(
    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
    fontSize = size,
    fontWeight = FontWeight.Normal
)

/**
 * Guarded confirmation for destructive actions. The confirm action is tinted with the danger
 * token so it reads differently from the dismiss action.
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
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = AppTheme.colors.surface,
        titleContentColor = AppTheme.colors.textMain,
        textContentColor = AppTheme.colors.textDim,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmLabel, color = AppTheme.colors.danger, style = MaterialTheme.typography.labelLarge)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(dismissLabel, color = AppTheme.colors.textDim, style = MaterialTheme.typography.labelLarge)
            }
        }
    )
}

/** Brand mark: accent tile with a sync glyph, used on the auth screen and the desktop rail. */
@Composable
fun BrandMark(size: androidx.compose.ui.unit.Dp = 44.dp, iconSize: androidx.compose.ui.unit.Dp = 24.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(size / 3))
            .background(
                Brush.linearGradient(
                    listOf(AppTheme.colors.accent, AppTheme.colors.accent.copy(alpha = 0.72f))
                )
            ),
        contentAlignment = Alignment.Center
    ) {
            Icon(
                Icons.Rounded.CloudSync,
                contentDescription = null,
            tint = AppTheme.colors.onAccent,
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

