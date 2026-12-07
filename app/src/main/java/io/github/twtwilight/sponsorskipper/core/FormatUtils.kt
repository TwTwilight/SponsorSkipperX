package io.github.twtwilight.sponsorskipper.core

import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

object FormatUtils {
    fun formatTimestamp(sec: Double): String {
        val totalSec = max(0, sec.roundToInt())
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    fun formatDurationZh(sec: Double): String {
        val s = max(0, sec.roundToInt())
        return when {
            s < 60 -> "${s}秒"
            s < 3600 -> "${s / 60}分${s % 60}秒"
            else -> "${s / 3600}时${(s % 3600) / 60}分"
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }
}
