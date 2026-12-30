package cn.duoshelf

/** Shares the EPUB reader controls and keeps the file open only for on-demand illustrations. */
internal class MobiBook private constructor(
    private val source: PreparedDocument, private val records: MobiRecords, private val markup: MobiMarkup,
    override val chapters: List<MobiChapter>
) : ReadingBook {
    companion object {
        fun open(source: PreparedDocument, valid: () -> Boolean): MobiBook {
            var records: MobiRecords? = null
            try {
                if (!valid()) throw Stopped()
                source.check()
                val db = MobiRecords(source.path)
                records = db
                val book = db.read(valid)
                val toc = MobiIndex(db, valid).assemble(book)
                val markup = MobiMarkup(book)
                val chapters = markup.chapters(toc, valid)
                source.check()
                return MobiBook(source, db, markup, chapters)
            } catch (error: Throwable) {
                try { records?.close() } finally { source.close() }
                if (error is Stopped || error is LocalFailure || error is Error) throw error
                throw LocalFailure(msg(R.string.mobi_invalid), error)
            }
        }
    }

    override fun chapter(index: Int, valid: () -> Boolean): PreviewDocument {
        if (!valid()) throw Stopped()
        source.check()
        return markup.render(chapters[index], valid).also { source.check() }
    }

    override fun pictures(page: PreviewPage, valid: () -> Boolean, consume: (BookPicture, ByteArray) -> Unit) {
        source.check()
        var budget = 12 * MIB
        for (part in page.pictures) {
            if (!valid()) throw Stopped()
            try {
                val data = records.record(part.path.toInt(), minOf(4 * MIB, budget))
                budget -= data.size
                if (isBookImage(data)) consume(part, data)
            } catch (e: Stopped) { throw e }
            catch (_: Exception) { /* A missing image leaves its alt text readable. */ }
        }
        source.check()
    }

    private fun isBookImage(data: ByteArray): Boolean {
        if (data.size < 12) return false
        fun match(offset: Int, s: String) = s.indices.all { data[offset + it].toInt() and 255 == s[it].code }
        return match(0, "\u00ff\u00d8\u00ff") || match(0, "\u0089PNG\r\n\u001a\n") ||
            match(0, "GIF8") || match(0, "BM") || (match(0, "RIFF") && match(8, "WEBP"))
    }

    override fun close() {
        try { records.close() } finally { source.close() }
    }
}
