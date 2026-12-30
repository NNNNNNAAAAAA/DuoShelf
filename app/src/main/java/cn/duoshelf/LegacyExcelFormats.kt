package cn.duoshelf

import java.math.BigDecimal
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToLong

/** XF -> number format. Common date/time formats use ISO dates independent of device time zone. */
internal class LegacyExcelFormats {
    private enum class Kind { NUMBER, DATE, TIME, DATETIME, DURATION }
    private val styles = ArrayList<Int>()
    private val custom = HashMap<Int, Kind>()
    var from1904 = false

    fun addStyle(id: Int) {
        require(styles.size < 8192) { msg(R.string.document_complex) }
        styles.add(id)
    }

    fun custom(id: Int, pattern: String) {
        require(custom.size < 4096) { msg(R.string.document_complex) }
        var quote = false
        var skip = false
        var bracket = false
        val tokens = StringBuilder()
        for (c in pattern.lowercase()) {
            when {
                skip -> skip = false
                c == '"' -> quote = !quote
                quote -> continue
                c in "\\_*" -> skip = true
                c == '[' -> bracket = true
                c == ']' -> bracket = false
                bracket -> continue
                c == ';' -> break
                c in "ymdhs" -> tokens.append(c)
            }
        }
        val time = 'h' in tokens || 's' in tokens
        val date = 'd' in tokens || 'y' in tokens || !time && 'm' in tokens
        custom[id] = when {
            pattern.contains("[h]", ignoreCase = true) -> Kind.DURATION
            date && time -> Kind.DATETIME
            date -> Kind.DATE
            time -> Kind.TIME
            else -> Kind.NUMBER
        }
    }

    fun rk(style: Int, raw: Int): String {
        val n = if (raw and 2 != 0) (raw shr 2).toDouble() else Double.fromBits((raw and -4).toLong() shl 32)
        return number(style, if (raw and 1 != 0) n / 100 else n)
    }

    fun number(style: Int, n: Double): String {
        require(n.isFinite()) { msg(R.string.office_structure) }
        val format = styles.getOrNull(style) ?: 0
        val kind = custom[format] ?: when (format) {
            in 14..17, in 27..31, in 34..36, in 50..58 -> Kind.DATE
            in 18..21, 32, 33, 45, 47 -> Kind.TIME
            22 -> Kind.DATETIME
            46 -> Kind.DURATION
            else -> Kind.NUMBER
        }
        if (kind == Kind.NUMBER || n !in 0.0..2958466.0) {
            if (n == 0.0) return "0"
            if (abs(n) !in 1e-12..1e16) return n.toString()
            return BigDecimal.valueOf(n).stripTrailingZeros().toPlainString()
        }
        val seconds = (n * 86400).roundToLong()
        val days = if (kind == Kind.DATE) n.toLong() else seconds / 86400
        val date = when {
            from1904 -> LocalDate.of(1904, 1, 1).plusDays(days).toString()
            days == 60L -> "1900-02-29" // Excel's historical leap-day convention
            else -> LocalDate.of(1899, 12, 31).plusDays(if (days > 60) days - 1 else days).toString()
        }
        if (kind == Kind.DATE) return date
        val hours = if (kind == Kind.DURATION) seconds / 3600 else seconds / 3600 % 24
        fun pair(v: Long) = v.toString().padStart(2, '0')
        val time = pair(hours) + ":" + pair(seconds / 60 % 60) + ":" + pair(seconds % 60)
        return if (kind == Kind.DATETIME) "$date $time" else time
    }
}
