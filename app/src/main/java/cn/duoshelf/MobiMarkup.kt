package cn.duoshelf

import java.nio.ByteBuffer
import java.nio.CharBuffer
import org.xml.sax.Attributes
import org.xml.sax.helpers.AttributesImpl

internal data class MobiChapter(val first: Int, val end: Int, override val label: String) : BookChapter

/** A bounded, text-only reader for legacy HTML and KF8 XHTML, including unquoted MOBI attributes. */
internal class MobiMarkup(private val book: MobiText) {
    private val raw = book.bytes
    private companion object {
        val ignored = setOf("head", "script", "style", "noscript", "iframe", "object", "audio", "video",
            "template", "form", "button", "rt", "rp", "canvas")
        val headings = setOf("h1", "h2", "h3")
        val empty = AttributesImpl()
        val entity = Regex("""&(#(?:[xX][0-9a-fA-F]{1,6}|[0-9]{1,7})|[A-Za-z][A-Za-z0-9]{1,14});""")
        val attribute = Regex("""([a-zA-Z_:][a-zA-Z0-9_:.-]{0,48})\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
        fun unescape(text: String): String {
            if ('&' !in text) return text
            return entity.replace(text) { match ->
                val key = match.groupValues[1]
                when {
                    key.startsWith('#') -> {
                        val number = if (key.startsWith("#x", true)) key.drop(2).toIntOrNull(16)
                            else key.drop(1).toIntOrNull()
                        if (number != null && number in 1..0x10ffff && number !in 0xd800..0xdfff)
                            String(Character.toChars(number)) else match.value
                    }
                    else -> htmlEntity(key) ?: match.value
                }
            }
        }
    }

    private fun image(attrs: Attributes): String? {
        val value = attrs.local("src").ifBlank { attrs.local("href") }.substringBefore('?').trim()
        if (value.startsWith("kindle:flow:", true)) {
            val flow = value.substring(12).toIntOrNull(32) ?: return null
            return book.flowImages[flow]?.toString()
        }
        val index = if (value.startsWith("kindle:embed:", true)) value.substring(13).toIntOrNull(32)
            else attrs.local("recindex").toIntOrNull()
        if (index == null || index !in 1..65535 || book.firstImage !in 1..65535) return null
        return (book.firstImage + index - 1).toString()
    }

    private fun attributes(from: Int, end: Int): Attributes {
        val attrs = AttributesImpl()
        val data = String(raw, from, end - from, book.charset).trimEnd().removeSuffix("/")
        for (match in attribute.findAll(data).take(64)) {
            val name = match.groupValues[1].substringAfterLast(':').lowercase()
            if (name == "src" || name == "href" || name == "recindex" || name == "alt") {
                val value = (match.groups[2] ?: match.groups[3] ?: match.groups[4])?.value.orEmpty()
                attrs.addAttribute("", name, name, "CDATA", unescape(value.take(512)))
            }
        }
        return attrs
    }

    private fun at(p: Int) = raw[p].toInt().toChar()

    // Validate the entire reconstructed stream with bounded memory only on recovery.
    // A second damaged region must not show up as replacement characters in later chapters.
    private fun validateRecovered(valid: () -> Boolean) {
        val input = ByteBuffer.wrap(raw)
        val chars = CharBuffer.allocate(4096)
        val decoder = Charsets.UTF_8.newDecoder()
        do {
            if (!valid()) throw Stopped()
            chars.clear()
            val result = decoder.decode(input, chars, true)
            mobiCheck(!result.isError)
        } while (result.isOverflow)
    }

    private fun walk(first: Int, end: Int, valid: () -> Boolean,
                     tag: (Int, String, Boolean, Attributes) -> Unit, text: (Int, Int) -> Unit) {
        var i = first
        var skip: String? = null
        var nodes = 0
        while (i < end) {
            if (!valid()) throw Stopped()
            if (++nodes > 1_000_000) throw LocalFailure(msg(R.string.document_too_large))
            val start = i
            if (at(i++) != '<') {
                while (i < end && at(i) != '<') {
                    if (i - start >= 8192 && raw[i].toInt() and 0xc0 != 0x80) break
                    i++
                }
                if (skip == null) text(start, i)
                continue
            }
            if (i + 2 < end && at(i) == '!' && at(i + 1) == '-' && at(i + 2) == '-') {
                i += 3
                while (i + 2 < end && !(at(i) == '-' && at(i + 1) == '-' && at(i + 2) == '>')) i++
                i += 3
                continue
            }
            val close = i < end && at(i) == '/'
            if (close) i++
            val nameStart = i
            while (i < end && at(i) in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789:-_") i++
            if (i == nameStart && (i == end || at(i) !in "!?")) {
                if (skip == null) text(start, i)
                continue
            }
            val name = String(raw, nameStart, minOf(i - nameStart, 64), Charsets.US_ASCII).lowercase()
            val attr = i
            var quote = ' '
            while (i < end) {
                val c = at(i)
                if (quote != ' ') {
                    if (c == quote) quote = ' '
                } else if (c == '"' || c == '\'') quote = c
                else if (c == '>' || c == '<') break
                i++
            }
            require(i - attr <= 64 * KIB)
            val until = i
            if (book.missing != null) mobiCheck(i < end && at(i) == '>')
            if (i < end && at(i) == '>') i++
            if (skip != null) {
                if (close && name == skip) skip = null
                continue
            }
            if (name.isEmpty()) continue
            if (name in ignored) {
                if (!close && at(until - 1) != '/') skip = name
                continue
            }
            val attrs = if (!close && (name == "img" || name == "image")) attributes(attr, until) else empty
            tag(start, name, close, attrs)
        }
    }

    /** Keep offsets only. A second walk decodes the chosen chapter and fetches no other pictures. */
    fun chapters(toc: Map<Int, String>, valid: () -> Boolean): List<MobiChapter> {
        val result = mutableListOf<MobiChapter>()
        val gap = book.missing
        if (gap != null) validateRecovered(valid)
        var gapVisible = gap == null
        val links = toc.entries.iterator()
        var link = if (links.hasNext()) links.next() else null
        var first = 0
        var label = ""
        var excerpt = ""
        var content = false
        var heading = false
        fun split(at: Int) {
            if (content) {
                if (result.size >= 4096) throw LocalFailure(msg(R.string.ebook_chapter_limit))
                val title = label.ifBlank { excerpt }.ifBlank {
                    if (result.isEmpty()) msg(R.string.book_cover) else msg(R.string.chapter_number, result.size + 1)
                }
                result.add(MobiChapter(first, at, title))
                label = ""
            }
            first = at
            excerpt = ""
            content = false
            heading = false
        }
        fun anchor(at: Int) {
            // Some conversions put a complete novel in one HTML file with no chapter marks.
            // Split on token boundaries before the per-chapter text budget can hide the ending.
            if (content && at - first >= 192 * KIB) split(at)
            while (true) {
                val point = link ?: return
                if (point.key > at) return
                split(at)
                label = unescape(point.value)
                link = if (links.hasNext()) links.next() else null
            }
        }
        walk(0, raw.size, valid, tag = { pos, name, close, attrs ->
            anchor(pos)
            when {
                name == "mbp:pagebreak" || name == "pagebreak" || name == "html" || name == "body" -> split(pos)
                name in headings -> {
                    if (!close && name != "h3" && toc.isEmpty()) split(pos)
                    heading = !close
                }
                !close && (name == "img" || name == "image") && image(attrs) != null -> content = true
            }
        }, text = { a, b ->
            anchor(a)
            if (gap != null && gap.first in a until b) {
                // A fragment insertion may move the gap, never let it hide adjacent text.
                mobiCheck((a until b).all { at(it).isWhitespace() })
                gapVisible = true
                content = true
            }
            if (excerpt.isEmpty() || heading || !content) {
                val line = unescape(String(raw, a, b - a, book.charset)).trim { it.isWhitespace() || it == '\uFEFF' || it < ' ' }
                if (line.isNotEmpty()) {
                    content = true
                    if (excerpt.isEmpty() || heading) excerpt = line.lineSequence().first().take(72)
                    heading = false
                }
            }
        })
        split(raw.size)
        mobiCheck(gapVisible)
        if (result.isEmpty()) throw LocalFailure(msg(R.string.mobi_unsupported))
        return result
    }

    fun render(part: MobiChapter, valid: () -> Boolean): PreviewDocument {
        val body = BookBody(::image)
        body.start("body", empty)
        var pre = false
        walk(part.first, part.end, valid, tag = { _, name, close, attrs ->
            if (name == "pre") pre = !close
            if (name != "body" && name != "html") {
                if (close) body.end(name) else body.start(name, attrs)
            }
        }, text = { a, b ->
            if (!body.truncated) {
                val gap = book.missing
                val value = if (gap != null && gap.first in a until b) msg(R.string.mobi_gap)
                    else unescape(String(raw, a, b - a, book.charset)).replace("\u0000", "")
                // Preserve preformatted text and runs of short verse lines. Ignore HTML indentation.
                val verse = '\n' in value && value.lineSequence().take(10).count { it.trim().length in 1..32 } >= 4
                if (pre || verse) value.lineSequence().forEachIndexed { index, line ->
                    if (index > 0) body.start("br", empty)
                    body.text(line)
                } else body.text(value)
            }
        })
        body.end("body")
        val note = listOf(if (book.missing != null) msg(R.string.mobi_partial) else "",
            if (book.version >= 8) "AZW3 / KF8" else "MOBI", book.title, book.author,
            if (body.truncated) msg(R.string.chapter_truncated) else "").filter { it.isNotBlank() }.joinToString(" · ")
        val pages = body.pages(part.label)
        val first = pages.first()
        if (first.title.isEmpty() || !first.text.startsWith(first.title)) return PreviewDocument(note, pages)
        return PreviewDocument(note, listOf(first.copy(title = "")) + pages.drop(1))
    }
}
