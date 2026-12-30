package cn.duoshelf

import org.xml.sax.Attributes
import java.io.Closeable
import java.util.zip.ZipFile

internal data class BookPicture(val start: Int, val end: Int, val path: String)

internal interface BookChapter { val label: String }

internal interface ReadingBook : Closeable {
    val chapters: List<BookChapter>
    fun chapter(index: Int, valid: () -> Boolean): PreviewDocument
    fun pictures(page: PreviewPage, valid: () -> Boolean, consume: (BookPicture, ByteArray) -> Unit)
}

/** A single ZIP stays open during reading. Chapter text and illustrations are fetched on demand. */
internal class EpubBook private constructor(
    private val source: PreparedDocument, private val zip: ZipFile, val publication: EpubPackage
) : ReadingBook {
    override val chapters get() = publication.chapters

    companion object {
        fun open(source: PreparedDocument, valid: () -> Boolean): EpubBook {
            try {
                if (!valid()) throw Stopped()
                val count = checkZipDirectory(source.path)
                val zip = ZipFile(source.path)
                try {
                    require(zip.size() == count) { msg(R.string.epub_incomplete) }
                    val book = EpubPackage.read(DocumentParts(zip, valid, epub = true))
                    source.check()
                    return EpubBook(source, zip, book)
                } catch (error: Throwable) {
                    zip.close()
                    throw error
                }
            } catch (error: Throwable) {
                source.close()
                if (error is Stopped || error is IllegalArgumentException || error is LocalFailure) throw error
                throw LocalFailure(msg(R.string.epub_open_failed), error)
            }
        }
    }

    private fun parts(valid: () -> Boolean) = DocumentParts(zip, valid, epub = true, alreadyChecked = true)

    override fun chapter(index: Int, valid: () -> Boolean): PreviewDocument {
        if (!valid()) throw Stopped()
        try {
            source.check()
            val chapter = chapters[index]
            val body = BookBody { attrs ->
                val url = attrs.local("src").ifEmpty { attrs.local("href") }
                epubPath(chapter.path, url)?.takeIf { it in publication.pictures }
            }
            parts(valid).parse(chapter.path, body::start, body::text, body::end)
            source.check()
            val pages = body.pages(chapter.label)
            val note = listOf("EPUB", publication.title, publication.author,
                if (body.truncated) msg(R.string.chapter_truncated) else "").filter { it.isNotBlank() }.joinToString(" · ")
            return PreviewDocument(note, pages)
        } catch (error: Exception) {
            if (error is Stopped || error is LocalFailure || error is IllegalArgumentException) throw error
            throw LocalFailure(msg(R.string.chapter_unavailable), error)
        }
    }

    override fun pictures(page: PreviewPage, valid: () -> Boolean, consume: (BookPicture, ByteArray) -> Unit) {
        source.check()
        val parts = parts(valid)
        for (picture in page.pictures) {
            if (!valid()) throw Stopped()
            try {
                consume(picture, parts.bytes(picture.path, 4 * MIB))
            } catch (e: Stopped) { throw e }
            catch (_: Exception) { /* Keep the descriptive text if an illustration cannot be shown. */ }
        }
        source.check()
    }

    override fun close() {
        try { zip.close() } finally { source.close() }
    }
}

/** Plain readable text and local, declared illustrations only. No WebView, CSS, scripts or external fetches. */
internal class BookBody(private val image: (Attributes) -> String?) {
    private companion object {
        const val LIMIT = 256 * KIB
        val ignored = setOf("script", "style", "noscript", "iframe", "object", "audio", "video",
            "template", "form", "button", "rt", "rp", "canvas", "head")
        val paragraph = setOf("p", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "pre", "section", "article")
        val row = setOf("div", "figure", "figcaption", "tr", "li", "ul", "ol", "dl", "dt", "dd")
    }
    private var body = false
    private var skip = 0
    private var pendingSpace = false
    private var heading = false
    private val title = StringBuilder()
    private val value = StringBuilder()
    private val illustrations = ArrayList<BookPicture>()
    private var total = 0
    private val pages = ArrayList<PreviewPage>()
    var truncated = false
        private set

    private fun flush() {
        val raw = value.toString().trimEnd()
        if (raw.isNotEmpty()) pages.add(PreviewPage("", raw, pictures = illustrations.toList()))
        value.setLength(0)
        illustrations.clear()
        pendingSpace = false
    }

    private fun line(count: Int) {
        pendingSpace = false
        if (value.length >= 5_000) flush()
        if (value.isEmpty()) return
        if (value.last() != '\n') { value.append('\n'); total++ }
        if (count > 1 && value.getOrNull(value.length - 2) != '\n') { value.append('\n'); total++ }
    }

    fun start(tag: String, a: Attributes) {
        if (skip > 0) { skip++; return }
        if (tag in ignored || a.getIndex("hidden") >= 0 || a.local("aria-hidden") == "true") { skip = 1; return }
        if (tag == "body") body = true
        if (!body || truncated) return
        when {
            tag in paragraph -> {
                line(2)
                if (tag in setOf("h1", "h2", "h3") && title.isEmpty()) heading = true
            }
            tag == "br" || tag in row -> {
                line(1)
                if (tag == "li") text("• ")
            }
            tag == "td" || tag == "th" -> pendingSpace = true
            tag == "img" || tag == "image" -> {
                val target = image(a)
                val desc = a.local("alt").trim().take(80).ifBlank { msg(R.string.illustration) }
                line(1)
                if (illustrations.size == 4) flush()
                val start = value.length
                value.append("〔").append(desc).append("〕")
                total += value.length - start
                if (target != null) illustrations.add(BookPicture(start, value.length, target))
                line(1)
            }
        }
        if (total >= LIMIT) truncated = true
    }

    fun text(s: String) {
        if (!body || skip > 0 || truncated) return
        if (heading && title.length < 120) title.append(s.take(120 - title.length))
        for (c in s) {
            if (c.isWhitespace() || c == '\u00a0') { pendingSpace = true; continue }
            if (total >= LIMIT && !c.isLowSurrogate()) { truncated = true; return }
            if (value.length >= TextPreview.PAGE && !c.isLowSurrogate()) flush()
            if (pendingSpace && value.isNotEmpty() && value.last() != '\n') { value.append(' '); total++ }
            pendingSpace = false
            value.append(c)
            total++
        }
    }

    fun end(tag: String) {
        if (skip > 0) { skip--; return }
        if (tag == "body") body = false
        if (!body || truncated) return
        if (tag in paragraph) { heading = false; line(2) }
        else if (tag in row) line(1)
    }

    fun pages(label: String): List<PreviewPage> {
        flush()
        if (pages.isEmpty()) return listOf(PreviewPage(label, msg(R.string.chapter_empty)))
        val heading = title.toString().trim()
        return pages.mapIndexed { index, page ->
            // Use an existing chapter heading once, without printing it twice.
            val same = index == 0 && heading.isNotBlank() && page.text.startsWith(heading)
            page.copy(title = if (same) "" else heading.ifBlank { label })
        }
    }
}
