package cn.duoshelf

import java.io.File
import java.util.BitSet

/** Common layout for .xls and .xlsx so row labels, search offsets and paging agree. */
internal fun appendSheetPages(pages: MutableList<PreviewPage>, name: String, rows: List<List<String>>) {
    val width = (rows.maxOfOrNull { it.size } ?: 1).coerceAtLeast(2)
    val columns = List(width) { if (it == 0) "#" else ('A' + it - 1).toString() }
    val title = name.ifBlank { msg(R.string.sheet) }
    for (chunk in rows.chunked(18)) {
        val grid = listOf(columns) + chunk
        pages.add(PreviewPage(title, grid.joinToString("\n") { it.joinToString("\t") }, grid))
    }
    if (rows.isEmpty()) pages.add(PreviewPage(title, msg(R.string.sheet_empty)))
}

/** Excel 97–2003 (BIFF8). Only visible sheets and cached values. No formula, VBA or link evaluation. */
internal object LegacyExcel {
    private const val CELL = 512
    private const val BOF = 0x0809
    private const val EOF = 0x000A
    private const val FILEPASS = 0x002F

    fun read(file: File, valid: () -> Boolean): PreviewDocument {
        val bytes = LegacyCompound(file, valid).use {
            it.stream("Workbook", 16 * MIB) ?: it.stream("Book", 16 * MIB)
        } ?: throw LocalFailure(msg(R.string.document_missing_body))
        return Workbook(bytes, valid).preview()
    }

    private fun expect(ok: Boolean) = require(ok) { msg(R.string.office_structure) }
    private fun encrypted(): Nothing = throw LocalFailure(msg(R.string.office_encrypted))

    /** Reads within one BIFF record at a time, never across a worksheet boundary. */
    private class Records(val data: ByteArray, start: Int, val limit: Int, val valid: () -> Boolean) {
        private var pos = start
        var end = start
            private set
        private var count = 0
        val left get() = end - pos

        fun next(): Int {
            if (++count % 128 == 1 && !valid()) throw Stopped()
            pos = end
            expect(limit - pos >= 4)
            end += 4
            val tag = u16()
            val n = u16()
            expect(n <= 8224 && n <= limit - end)
            end += n
            if (tag == FILEPASS) encrypted()
            return tag
        }

        fun begin(type: Int) {
            require(next() == BOF && u16() == 0x0600) { msg(R.string.office_other_app) }
            expect(u16() == type)
        }

        fun u8(): Int {
            expect(left > 0)
            return data[pos++].toInt() and 255
        }
        fun u16() = u8() or (u8() shl 8)
        fun int() = u16() or (u16() shl 16)
        fun long() = (int().toLong() and 0xffffffffL) or (int().toLong() shl 32)

        fun more() { if (left == 0) expect(next() == 0x003C && left > 0) }

        // An SST may span many CONTINUE records. Only a split inside the characters
        // has an extra encoding flag. Rich-text runs and phonetic data are skipped.
        fun text(length: Int = u16()): String {
            val flags = u8()
            expect(length <= 32767 && flags and 0xf2 == 0)
            val runs = if (flags and 8 != 0) u16() else 0
            val phonetic = if (flags and 4 != 0) int() else 0
            expect(phonetic in 0..limit)
            var wide = flags and 1 != 0
            var characters = length
            val out = StringBuilder(minOf(CELL + 1, length))
            while (characters > 0) {
                if (left == 0) {
                    more()
                    val encoding = u8()
                    expect(encoding <= 1)
                    wide = encoding != 0
                }
                val stride = if (wide) 2 else 1
                val n = minOf(characters, left / stride)
                expect(n > 0)
                val copied = minOf(n, CELL + 1 - out.length)
                repeat(copied) { out.append((if (wide) u16() else u8()).toChar()) }
                pos += stride * (n - copied)
                characters -= n
            }
            var ignore = 4 * runs + phonetic
            while (ignore > 0) {
                more()
                val skip = minOf(ignore, left)
                pos += skip
                ignore -= skip
            }
            return out.toString()
        }
    }

    private class Workbook(private val data: ByteArray, private val valid: () -> Boolean) {
        private val formats = LegacyExcelFormats()
        private val strings = ArrayList<String>()
        private var budget = 128 * KIB
        private var limited = false

        fun preview(): PreviewDocument {
            val sheets = linkedMapOf<Int, String>()
            val offsets = sortedSetOf(data.size)
            val r = Records(data, 0, data.size, valid)
            r.begin(5)
            while (true) {
                when (r.next()) {
                    0x0085 -> { // BoundSheet8
                        val pos = r.int()
                        expect(pos in 0 until data.size && offsets.add(pos))
                        require(offsets.size <= 513) { msg(R.string.document_complex) }
                        val visible = r.u8() and 3 == 0
                        val worksheet = r.u8() == 0
                        val n = r.u8()
                        expect(n in 1..31)
                        val name = r.text(n)
                        if (visible && worksheet) sheets[pos] = name
                    }
                    0x00FC -> sharedStrings(r)
                    0x0022 -> formats.from1904 = r.u16() == 1
                    0x00E0 -> { r.u16(); formats.addStyle(r.u16()) }
                    0x041E -> formats.custom(r.u16(), r.text())
                    EOF -> break
                }
            }
            require(sheets.isNotEmpty()) { msg(R.string.no_sheets) }
            expect(offsets.first() >= r.end)
            limited = sheets.size > 12
            val ends = offsets.zipWithNext().toMap()
            val pages = ArrayList<PreviewPage>()
            for ((offset, title) in sheets.entries.take(12)) {
                val sheet = Records(data, offset, ends.getValue(offset), valid)
                sheet.begin(0x0010)
                appendSheetPages(pages, title, rows(sheet))
                if (budget <= 0) break
            }
            return PreviewDocument(msg(R.string.excel_values) + if (limited) " · " + msg(R.string.truncated) else "", pages)
        }

        private fun sharedStrings(r: Records) {
            val total = r.int()
            val count = r.int()
            expect(strings.isEmpty() && count in 0..total)
            require(count <= 60_000) { msg(R.string.too_much_sheet_text) }
            var chars = 0
            repeat(count) {
                r.more()
                val value = r.text()
                chars += value.length
                require(chars <= MIB) { msg(R.string.too_much_sheet_text) }
                strings.add(value)
            }
        }

        private fun rows(r: Records): List<List<String>> {
            val rows = sortedMapOf<Int, MutableList<String>>()
            val hidden = BitSet()
            val hiddenColumns = BitSet()
            fun put(row: Int, col: Int, value: () -> String) {
                expect(col in 0..255)
                if (hidden[row] || hiddenColumns[col]) return
                if (col >= 20 || budget <= 0 || (rows.size >= 300 && row !in rows)) {
                    limited = true
                    return
                }
                val cells = rows.getOrPut(row) { mutableListOf((row + 1).toString()) }
                var text = value()
                if (text.length > CELL) {
                    limited = true
                    val stop = if (text[CELL - 2].isHighSurrogate()) CELL - 2 else CELL - 1
                    text = text.take(stop) + "…"
                }
                while (cells.size <= col + 1) cells.add("")
                cells[col + 1] = text
                budget -= text.length + 1
                if (budget <= 0) limited = true
            }
            var pending: Pair<Int, Int>? = null
            var depth = 0
            while (true) {
                val tag = r.next()
                when {
                    tag == BOF -> { depth++; continue }
                    tag == EOF -> { if (depth == 0) break; depth--; continue }
                    depth != 0 -> continue
                }
                when (tag) {
                    0x0208 -> { // ROW
                        val row = r.u16()
                        repeat(5) { r.u16() }
                        if (r.u16() and 0x20 != 0) hidden.set(row)
                    }
                    0x007D -> { // COLINFO
                        val first = r.u16()
                        val last = r.u16()
                        r.u16(); r.u16()
                        if (r.u16() and 1 != 0 && first <= last && first < 20)
                            hiddenColumns.set(first, minOf(last + 1, 20))
                    }
                    0x00BD -> { // MULRK
                        val row = r.u16()
                        val first = r.u16()
                        val n = (r.left - 2) / 6
                        expect(n in 1..256 && r.left == n * 6 + 2)
                        repeat(n) { i ->
                            val xf = r.u16()
                            val rk = r.int()
                            put(row, first + i) { formats.rk(xf, rk) }
                        }
                        expect(r.u16() == first + n - 1)
                    }
                    0x0207 -> { // STRING following a formula
                        val (row, col) = pending ?: throw LocalFailure(msg(R.string.office_structure))
                        val text = r.text()
                        put(row, col) { text }
                        pending = null
                    }
                    0x00FD, 0x0204, 0x00D6, 0x0203, 0x027E, 0x0205, 0x0006 -> {
                        expect(pending == null)
                        val row = r.u16()
                        val col = r.u16()
                        val xf = r.u16()
                        when (tag) {
                            0x00FD -> {
                                val index = r.int()
                                expect(index in strings.indices)
                                put(row, col) { strings[index] }
                            }
                            0x0204, 0x00D6 -> {
                                val text = r.text()
                                put(row, col) { text }
                            }
                            0x027E -> {
                                val rk = r.int()
                                put(row, col) { formats.rk(xf, rk) }
                            }
                            0x0205 -> {
                                val code = r.u8()
                                val error = r.u8() != 0
                                put(row, col) { result(code, error) }
                            }
                            else -> {
                                val bits = r.long()
                                if (tag == 0x0006 && bits ushr 48 == 0xffffL) {
                                    val code = (bits ushr 16).toInt() and 255
                                    when (val type = bits.toInt() and 255) {
                                        0 -> pending = row to col
                                        1, 2 -> put(row, col) { result(code, type == 2) }
                                        3 -> put(row, col) { "" }
                                        else -> throw LocalFailure(msg(R.string.office_structure))
                                    }
                                } else put(row, col) { formats.number(xf, Double.fromBits(bits)) }
                            }
                        }
                    }
                }
            }
            expect(pending == null)
            return rows.values.toList()
        }

        private fun result(code: Int, error: Boolean): String {
            if (!error) return if (code == 0) "FALSE" else "TRUE"
            return when (code) {
                0 -> "#NULL!"
                7 -> "#DIV/0!"
                15 -> "#VALUE!"
                23 -> "#REF!"
                29 -> "#NAME?"
                36 -> "#NUM!"
                42 -> "#N/A"
                else -> "#ERROR!"
            }
        }
    }
}
