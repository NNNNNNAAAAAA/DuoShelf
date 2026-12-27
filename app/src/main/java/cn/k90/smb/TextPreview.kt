package cn.k90.smb

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal data class PreviewPage(val title: String, val text: String, val rows: List<List<String>> = emptyList(),
                                val pictures: List<BookPicture> = emptyList())
internal data class PreviewDocument(val note: String, val pages: List<PreviewPage>) {
    init { require(pages.isNotEmpty()) }
}

internal object TextPreview {
    const val BYTES = 256 * KIB
    const val PAGE = 8000
    val encodings = listOf("自动", "UTF-8", "GB18030", "UTF-16LE", "UTF-16BE", "Big5", "ISO-8859-1")
    private val extensions = ("txt md markdown log ini cfg conf config properties csv tsv srt vtt ass ssa lrc nfo " +
        "json jsonl xml yml yaml toml html htm css js tsx kt java py sh c cpp h hpp rs go sql " +
        "gradle kts lua php vue jsx bat ps1 diff patch tex rst cue m3u m3u8 sub").split(' ').toSet()
    private val names = setOf("readme", "license", "notice", "changelog", "makefile", "dockerfile", ".gitignore")
    fun supports(name: String) = name.lowercase() in names || name.substringAfterLast('.', "").lowercase() in extensions

    fun pages(value: String, title: String = ""): List<PreviewPage> {
        if (value.isBlank()) return listOf(PreviewPage(title, "（没有可预览的文字）"))
        val pages = ArrayList<PreviewPage>()
        var first = 0
        while (first < value.length) {
            var end = minOf(first + PAGE, value.length)
            if (end < value.length) {
                val line = value.lastIndexOf('\n', end - 1)
                if (line > first + PAGE / 2) end = line + 1
                if (value[end - 1].isHighSurrogate()) end--
            }
            pages.add(PreviewPage(title, value.substring(first, end)))
            first = end
        }
        return pages
    }

    fun decode(bytes: ByteArray, truncated: Boolean, encoding: String = encodings.first()): PreviewDocument {
        require(bytes.size <= BYTES)
        fun byte(i: Int) = bytes.getOrNull(i)?.toInt()?.and(255)
        val bom = when {
            byte(0) == 0xef && byte(1) == 0xbb && byte(2) == 0xbf -> "UTF-8"
            byte(0) == 0xff && byte(1) == 0xfe -> "UTF-16LE"
            byte(0) == 0xfe && byte(1) == 0xff -> "UTF-16BE"
            else -> null
        }
        fun read(charset: String, strict: Boolean): String {
            val decoder = Charset.forName(charset).newDecoder()
            if (!strict) decoder.onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
            val chars = CharBuffer.allocate(bytes.size + 1)
            val result = decoder.decode(ByteBuffer.wrap(bytes), chars, !truncated)
            if (result.isError) result.throwException()
            chars.flip()
            return chars.toString().removePrefix("\uFEFF")
        }
        val automatic = encoding == encodings.first()
        var chosen = if (automatic) bom ?: "UTF-8" else encoding
        val decoded = try {
            read(chosen, automatic && bom == null)
        } catch (_: CharacterCodingException) {
            chosen = "GB18030"
            read(chosen, false)
        }
        val text = decoded.replace("\r\n", "\n").replace('\r', '\n')
        val controls = text.count { it < ' ' && it != '\t' && it != '\n' }
        require('\u0000' !in text && controls <= text.length / 30 + 1) {
            "文件可能是二进制，或编码不匹配。可切换编码或选择其他应用"
        }
        val note = chosen + if (truncated) " · 仅预览前 256 KiB" else " · 只读"
        return PreviewDocument(note, pages(text))
    }
}
