package com.rsync.app.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.rsync.app.L10n
import com.rsync.app.LocalLang

/** Human readable byte size. */
fun formatBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    val kb = 1024L
    val mb = kb * 1024
    val gb = mb * 1024
    return when {
        safe >= gb -> "${safe / gb}.${(safe % gb) * 10 / gb} GB"
        safe >= mb -> "${safe / mb}.${(safe % mb) * 10 / mb} MB"
        safe >= kb -> "${safe / kb}.${(safe % kb) * 10 / kb} KB"
        else -> "$safe B"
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
 * Pure relative timestamp formatter (e.g. "5 min ago"), returning a dash for unknown/non-positive
 * timestamps and clamping future timestamps to "just now".
 */
internal fun formatRelativeTime(epochMillis: Long?, nowMillis: Long, lang: String): String {
    if (epochMillis == null || epochMillis <= 0L) return "—"
    val delta = (nowMillis - epochMillis).coerceAtLeast(0L)
    val minutes = delta / 60_000L
    val hours = minutes / 60L
    val days = hours / 24L
    return when {
        minutes < 1 -> L10n.tr(lang, "time_just_now")
        minutes < 60 -> L10n.tr(lang, "time_minutes_ago", minutes)
        hours < 24 -> L10n.tr(lang, "time_hours_ago", hours)
        else -> L10n.tr(lang, "time_days_ago", days)
    }
}

/** Relative timestamp such as "5 min ago", falling back to a dash for unknown values. */
@Composable
fun relativeTime(epochMillis: Long?): String =
    formatRelativeTime(epochMillis, com.rsync.shared.nowMillis(), LocalLang.current)
