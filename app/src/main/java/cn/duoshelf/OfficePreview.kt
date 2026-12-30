package cn.duoshelf

import java.io.File
import java.util.zip.ZipFile

internal object OfficePreview {
    private const val TEXT_CAP = 128 * KIB
    private const val SHEETS = 12
    private const val SLIDES = 80
    private const val ROWS = 300
    private const val COLS = 20
    private const val CELL = 512

    fun supports(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("docx", "xlsx", "pptx", "doc", "xls", "ppt")

    fun read(file: File, name: String, valid: () -> Boolean = { true }): PreviewDocument {
        try {
            if (!valid()) throw Stopped()
            val extension = name.substringAfterLast('.').lowercase()
            when (extension) {
                "doc" -> return LegacyWord.read(file, valid)
                "xls" -> return LegacyExcel.read(file, valid)
                "ppt" -> return LegacySlides.read(file, valid)
            }
            val count = checkZipDirectory(file, 8192)
            return ZipFile(file).use { zip ->
                require(zip.size() == count) { msg(R.string.office_structure) }
                val parts = OfficeParts(zip, valid)
                when (extension) {
                    "docx" -> prose(parts, false)
                    "pptx" -> prose(parts, true)
                    "xlsx" -> sheets(parts)
                    else -> throw LocalFailure(msg(R.string.office_other_app))
                }
            }
        } catch (e: Exception) {
            when (e) {
                is Stopped, is LocalFailure -> throw e
                is IllegalArgumentException -> throw e
                else -> throw LocalFailure(msg(R.string.office_unavailable), e)
            }
        }
    }

    private fun prose(parts: OfficeParts, slides: Boolean): PreviewDocument {
        val paths = if (slides) parts.orderedParts("ppt", "presentation", "sldId", "slides").map { it.second }
            else listOf("word/document.xml")
        require(paths.isNotEmpty()) { msg(R.string.no_slides) }
        var remaining = TEXT_CAP
        var limited = paths.size > SLIDES
        val pages = ArrayList<PreviewPage>()
        for ((i, path) in paths.take(SLIDES).withIndex()) {
            val out = StringBuilder()
            var inText = false
            fun add(value: String) {
                if (value.length > remaining) limited = true
                val count = minOf(value.length, remaining)
                out.append(value, 0, count)
                remaining -= count
            }
            parts.parse(path, begin = { tag, _ ->
                when (tag) {
                    "t" -> inText = true
                    "tab" -> add("\t")
                    "br", "cr" -> add("\n")
                }
            }, text = { if (inText) add(it) }, end = { tag ->
                when (tag) {
                    "t" -> inText = false
                    "p" -> add("\n")
                    "tc" -> add("\t")
                }
            })
            if (out.lastOrNull()?.isHighSurrogate() == true) out.deleteCharAt(out.lastIndex)
            pages.addAll(TextPreview.pages(out.toString().trimEnd(), if (slides) msg(R.string.slide_number, i + 1) else ""))
            if (remaining == 0) { limited = true; break }
        }
        val mode = if (slides) msg(R.string.ppt_text) else msg(R.string.word_text)
        return PreviewDocument(mode + " · " + msg(R.string.limited_formatting) + if (limited) " · " + msg(R.string.truncated) else "", pages)
    }

    private fun strings(parts: OfficeParts): List<String> {
        val path = "xl/sharedStrings.xml"
        if (!parts.has(path)) return emptyList()
        val values = ArrayList<String>()
        val current = StringBuilder()
        var include = false
        var phonetic = false
        var total = 0
        parts.parse(path, begin = { tag, _ ->
            when (tag) {
                "si" -> current.setLength(0)
                "rPh" -> phonetic = true
                "t" -> include = !phonetic
            }
        }, text = { if (include && current.length <= CELL) current.append(it.take(CELL + 1 - current.length)) },
            end = { tag ->
                when (tag) {
                    "rPh" -> phonetic = false
                    "t" -> include = false
                    "si" -> {
                        total += current.length
                        require(total <= MIB && values.size < 60_000) { msg(R.string.too_much_sheet_text) }
                        values.add(current.toString())
                    }
                }
            })
        return values
    }

    private fun sheets(parts: OfficeParts): PreviewDocument {
        val sheets = parts.orderedParts("xl", "workbook", "sheet", "worksheets")
        require(sheets.isNotEmpty()) { msg(R.string.no_sheets) }
        val shared = strings(parts)
        val pages = ArrayList<PreviewPage>()
        var limited = sheets.size > SHEETS
        var budget = TEXT_CAP
        for ((name, path) in sheets.take(SHEETS)) {
            val rows = ArrayList<List<String>>()
            var row: MutableList<String>? = null
            var column = 0
            var rowNumber = 0
            var type = ""
            var text = false
            var inCell = false
            val value = StringBuilder()
            parts.parse(path, begin = { tag, attr ->
                when (tag) {
                    "row" -> {
                        rowNumber = attr.getValue("r")?.toIntOrNull() ?: (rowNumber + 1)
                        if (rows.size >= ROWS || budget <= 0) limited = true
                        else if (attr.getValue("hidden") !in setOf("1", "true")) row = mutableListOf(rowNumber.toString())
                        column = 0
                    }
                    "c" -> {
                        val ref = attr.getValue("r").orEmpty().take(4).takeWhile { it in 'A'..'Z' }
                        column = if (ref.isEmpty()) column + 1 else ref.fold(0) { acc, c -> acc * 26 + (c - 'A') + 1 }
                        if (column > COLS) limited = true
                        type = attr.getValue("t").orEmpty()
                        inCell = true
                        value.setLength(0)
                    }
                    "v" -> text = inCell
                    "t" -> text = inCell && type == "inlineStr"
                }
            }, text = { if (text && value.length <= CELL) value.append(it.take(CELL + 1 - value.length)) }, end = { tag ->
                when (tag) {
                    "t", "v" -> text = false
                    "c" -> {
                        inCell = false
                        val cells = row
                        if (cells != null && column in 1..COLS && budget > 0) {
                            val raw = value.toString()
                            val resolved = when (type) {
                                "s" -> shared.getOrNull(raw.toIntOrNull() ?: -1).orEmpty()
                                "b" -> if (raw == "1") "TRUE" else "FALSE"
                                else -> raw
                            }
                            if (resolved.length > CELL) limited = true
                            val cell = if (resolved.length > CELL) resolved.take(CELL - 1) + "…" else resolved
                            while (cells.size <= column) cells.add("")
                            cells[column] = cell
                            budget -= cell.length + 1
                            if (budget <= 0) limited = true
                        }
                    }
                    "row" -> { row?.let { rows.add(it) }; row = null }
                }
            })
            appendSheetPages(pages, name, rows)
            if (budget <= 0) break
        }
        return PreviewDocument(msg(R.string.excel_values) + if (limited) " · " + msg(R.string.truncated) else "", pages)
    }
}
