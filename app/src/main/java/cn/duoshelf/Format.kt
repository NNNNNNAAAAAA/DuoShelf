package cn.duoshelf

import kotlin.math.ceil

fun formatSize(bytes: Long): String {
    if (bytes < 0) return "—"
    if (bytes < KIB) return "$bytes B"
    val unit = when {
        bytes < MIB -> KIB.toLong() to "KiB"
        bytes < 1024L * MIB -> MIB.toLong() to "MiB"
        else -> 1024L * MIB to "GiB"
    }
    return String.format(AppText.locale, "%.2f %s", bytes.toDouble() / unit.first, unit.second)
}

fun speed(value: Double) = String.format(AppText.locale, "%.1f", value)

fun eta(remaining: Long, rate: Double): String {
    if (remaining <= 0) return msg(R.string.duration_seconds, 0)
    if (rate <= 0) return msg(R.string.calculating)
    val secs = ceil(remaining / (rate * 1_000_000)).toLong()
    return when {
        secs >= 3600 -> msg(R.string.duration_hours, secs / 3600, secs / 60 % 60)
        secs >= 60 -> msg(R.string.duration_minutes, secs / 60, secs % 60)
        else -> msg(R.string.duration_seconds, secs)
    }
}
