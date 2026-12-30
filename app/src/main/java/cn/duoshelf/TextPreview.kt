package cn.duoshelf

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal data class PreviewPage(val title: String, val text: String, val rows: List<List<String>> = emptyList(),
                                val pictures: List<BookPicture> = emptyList(), val code: List<CodeSpan> = emptyList())
internal data class PreviewDocument(val note: String, val pages: List<PreviewPage>, val html: String? = null) {
    init { require(pages.isNotEmpty()) }
}

internal object TextPreview {
    const val BYTES = 256 * KIB
    const val PAGE = 8000
    val encodings = listOf("", "UTF-8", "GB18030", "UTF-16LE", "UTF-16BE", "Big5", "ISO-8859-1")
    private val extensions = ("txt log config csv tsv srt vtt ass ssa lrc nfo " +
        "bat tex rst cue m3u m3u8 sub").split(' ').toSet()
    private val names = setOf("readme", "license", "notice", "changelog")
    fun supports(name: String) = name.lowercase() in names || name.substringAfterLast('.', "").lowercase() in extensions ||
        (!CodeSyntax.ambiguous(name) && CodeSyntax.language(name) != null)

    fun hasLayout(name: String) = HtmlPreview.supports(name) || MarkdownPreview.supports(name)
    fun limit(name: String) = if (HtmlPreview.supports(name)) HtmlPreview.BYTES else BYTES

    fun pages(value: String, title: String = ""): List<PreviewPage> {
        if (value.isBlank()) return listOf(PreviewPage(title, msg(R.string.no_text)))
        val pages = ArrayList<PreviewPage>()
        var first = 0
        while (first < value.length) {
            var end = minOf(first + PAGE, value.length)
            if (end < value.length) {
                // A minified web page can be one long line. Never rescan earlier pages.
                for (line in end - 1 downTo first + PAGE / 2 + 1) {
                    if (value[line] == '\n') { end = line + 1; break }
                }
                if (value[end - 1].isHighSurrogate()) end--
            }
            pages.add(PreviewPage(title, value.substring(first, end)))
            first = end
        }
        return pages
    }

    fun decode(bytes: ByteArray, truncated: Boolean, encoding: String = encodings.first(),
               name: String = ""): PreviewDocument {
        val html = HtmlPreview.supports(name)
        require(bytes.size <= limit(name))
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
        val declared = if (automatic && html && bom == null) HtmlPreview.charset(bytes)?.takeIf(Charset::isSupported) else null
        var chosen = if (automatic) bom ?: declared ?: "UTF-8" else encoding
        val decoded = try {
            read(chosen, automatic && bom == null && declared == null)
        } catch (_: CharacterCodingException) {
            chosen = "GB18030"
            read(chosen, false)
        }
        val text = decoded.replace("\r\n", "\n").replace('\r', '\n')
        val controls = text.count { it < ' ' && it != '\t' && it != '\n' }
        require('\u0000' !in text && controls <= text.length / 30 + 1) {
            msg(R.string.binary_or_encoding)
        }
        val note = chosen + " · " + msg(when {
            !truncated -> R.string.readonly
            html -> R.string.html_truncated
            else -> R.string.text_truncated
        })
        val parts = if (hasLayout(name) && text.isBlank()) listOf(PreviewPage("", text)) else pages(text)
        val language = CodeSyntax.language(name) ?: return PreviewDocument(note, parts)
        val page = when {
            html -> HtmlPreview.page(text)
            MarkdownPreview.supports(name) -> MarkdownPreview.page(text)
            else -> null
        }
        return PreviewDocument("$language · $note", CodeSyntax.highlight(text, parts, language), page)
    }
}
