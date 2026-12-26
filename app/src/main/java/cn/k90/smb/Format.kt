package cn.k90.smb

import java.util.Locale
import kotlin.math.ceil

fun formatSize(bytes: Long): String {
    if (bytes < 0) return "—"
    if (bytes < KIB) return "$bytes B"
    val unit = when {
        bytes < MIB -> KIB.toLong() to "KiB"
        bytes < 1024L * MIB -> MIB.toLong() to "MiB"
        else -> 1024L * MIB to "GiB"
    }
    return String.format(Locale.ROOT, "%.2f %s", bytes.toDouble() / unit.first, unit.second)
}

fun speed(value: Double) = String.format(Locale.ROOT, "%.1f", value)

fun eta(remaining: Long, rate: Double): String {
    if (remaining <= 0) return "0 秒"
    if (rate <= 0) return "计算中"
    val secs = ceil(remaining / (rate * 1_000_000)).toLong()
    return when {
        secs >= 3600 -> (secs / 3600).toString() + " 时 " + (secs / 60 % 60) + " 分"
        secs >= 60 -> (secs / 60).toString() + " 分 " + secs % 60 + " 秒"
        else -> "$secs 秒"
    }
}
