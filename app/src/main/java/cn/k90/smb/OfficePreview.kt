package cn.k90.smb

import java.io.File
import java.util.zip.ZipFile

internal object OfficePreview {
    private const val TEXT_CAP = 128 * KIB
    private const val SHEETS = 12
    private const val SLIDES = 80
    private const val ROWS = 300
    private const val COLS = 20
    private const val PER_PAGE = 18
    private const val CELL = 512

    fun supports(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("docx", "xlsx", "pptx")

    fun read(file: File, name: String, valid: () -> Boolean = { true }): PreviewDocument {
        try {
            val count = checkZipDirectory(file, 8192)
            return ZipFile(file).use { zip ->
                require(zip.size() == count) { "文档结构异常" }
                val parts = OfficeParts(zip, valid)
                when (name.substringAfterLast('.').lowercase()) {
                    "docx" -> prose(parts, false)
                    "pptx" -> prose(parts, true)
                    "xlsx" -> sheets(parts)
                    else -> throw LocalFailure("请使用其他应用打开此格式")
                }
            }
        } catch (e: Exception) {
            when (e) {
                is Stopped -> throw e
                is IllegalArgumentException -> throw e
                else -> throw LocalFailure("无法预览，文档可能已加密、损坏或排版过于复杂。可用其他应用打开", e)
            }
        }
    }

    private fun prose(parts: OfficeParts, slides: Boolean): PreviewDocument {
        val paths = if (slides) parts.orderedParts("ppt", "presentation", "sldId", "slides").map { it.second }
            else listOf("word/document.xml")
        require(paths.isNotEmpty()) { "没有可预览的幻灯片" }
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
            pages.addAll(TextPreview.pages(out.toString().trimEnd(), if (slides) "第 " + (i + 1) + " 张幻灯片" else ""))
            if (remaining == 0) { limited = true; break }
        }
        val mode = if (slides) "PPT 文字" else "Word 正文"
        return PreviewDocument(mode + " · 不含完整排版" + if (limited) " · 已截断" else "", pages)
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
                        require(total <= MIB && values.size < 60_000) { "表格文本过多，请用其他应用打开" }
                        values.add(current.toString())
                    }
                }
            })
        return values
    }

    private fun sheets(parts: OfficeParts): PreviewDocument {
        val sheets = parts.orderedParts("xl", "workbook", "sheet", "worksheets")
        require(sheets.isNotEmpty()) { "没有可预览的工作表" }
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
            val width = (rows.maxOfOrNull { it.size } ?: 1).coerceAtLeast(2)
            val columns = List(width) { if (it == 0) "#" else ('A' + it - 1).toString() }
            val title = name.ifBlank { "工作表" }
            for (chunk in rows.chunked(PER_PAGE)) {
                val grid = listOf(columns) + chunk
                pages.add(PreviewPage(title, grid.joinToString("\n") { it.joinToString("\t") }, grid))
            }
            if (rows.isEmpty()) pages.add(PreviewPage(title, "（空工作表）"))
            if (budget <= 0) break
        }
        return PreviewDocument("Excel · 原始值及公式缓存" + if (limited) " · 已截断" else "", pages)
    }
}
