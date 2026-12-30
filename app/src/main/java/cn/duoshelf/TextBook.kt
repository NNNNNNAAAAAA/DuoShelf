package cn.duoshelf

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * A bounded index of seek points for plain-text books. Keep offsets, not a second copy of the
 * book. Each block ends at a decoder boundary, even in a single very long line. The index and
 * the chapter reader normalise line breaks identically, including CRLF across blocks.
 */
internal class TextBook private constructor(
    private val source: PreparedDocument, private var index: Index
) : ReadingBook {
    private data class Block(val start: Long, val length: Int, val at: Int, val dropLf: Boolean)
    private data class Heading(val start: Int, override val label: String) : BookChapter
    private data class Index(val encoding: String, val blocks: List<Block>, val entries: List<Heading>, val end: Int)
    override val chapters: List<BookChapter> get() = index.entries

    companion object {
        const val LIMIT_MIB = 128
        private const val BLOCK = 64 * KIB
        private const val SECTION = 64 * KIB
        private const val MAX_HEADINGS = 12_000
        private val heading = Regex(
            """^(?:第[〇零一二三四五六七八九十百千万两廿壹贰叁肆伍陆柒捌玖拾0-9０-９ ]{1,20}[章回卷节部篇集話话]|(?:chapter|part|book|kapitel|cap[ií]tulo|глава|розділ)\s+(?:\d{1,8}|[ivxlcdm]{1,10})\b|序章$|楔子$|尾声$|后记$)""",
            RegexOption.IGNORE_CASE
        )

        fun open(source: PreparedDocument, encoding: String, valid: () -> Boolean): TextBook {
            try {
                return TextBook(source, scan(source, encoding, valid))
            } catch (error: Throwable) {
                source.close()
                throw error
            }
        }

        private fun scan(source: PreparedDocument, encoding: String, valid: () -> Boolean): Index {
            require(encoding in TextPreview.encodings)
            if (!valid()) throw Stopped()
            source.check()
            val result = RandomAccessFile(source.path, "r").use { input ->
                require(input.length() <= LIMIT_MIB.toLong() * MIB) { msg(R.string.document_too_large) }
                val a = input.read()
                val b = input.read()
                val bom = when {
                    a == 0xff && b == 0xfe -> "UTF-16LE"
                    a == 0xfe && b == 0xff -> "UTF-16BE"
                    a == 0xef && b == 0xbb && input.read() == 0xbf -> "UTF-8"
                    else -> null
                }
                val automatic = encoding.isEmpty() && bom == null
                try {
                    buildIndex(input, encoding.ifEmpty { bom ?: "UTF-8" }, automatic, valid)
                } catch (_: CharacterCodingException) {
                    // Detect legacy Chinese encoding even after a large ASCII preamble.
                    buildIndex(input, "GB18030", false, valid)
                }
            }
            source.check()
            return result
        }

        private fun normalise(text: String, first: Boolean, dropLf: Boolean): String {
            val value = when {
                first -> text.removePrefix("\uFEFF")
                dropLf -> text.removePrefix("\n")
                else -> text
            }
            return value.replace("\r\n", "\n").replace('\r', '\n')
        }

        // Some Android decoders consume incomplete scalar prefixes. Seek points must be
        // independently decodable, even on a line several megabytes long.
        internal fun completePrefix(bytes: ByteArray, encoding: String): Int {
            val end = bytes.size
            fun byte(i: Int) = bytes[i].toInt() and 255
            when (encoding) {
                "UTF-8" -> {
                    var lead = end - 1
                    while (lead > 0 && end - lead < 4 && byte(lead) in 0x80..0xbf) lead--
                    val count = when (byte(lead)) {
                        in 0xc2..0xdf -> 2
                        in 0xe0..0xef -> 3
                        in 0xf0..0xf4 -> 4
                        else -> 1
                    }
                    if (lead + count > end) return lead
                }
                "UTF-16LE", "UTF-16BE" -> {
                    val high = byte(if (encoding == "UTF-16LE") end - 1 else end - 2)
                    if (high in 0xd8..0xdb) return end - 2
                }
                "Big5", "GB18030" -> {
                    var cursor = 0
                    while (cursor < end) {
                        val count = when {
                            byte(cursor) !in 0x81..0xfe -> 1
                            encoding == "GB18030" && cursor + 1 < end && byte(cursor + 1) in 0x30..0x39 -> 4
                            else -> 2
                        }
                        if (cursor + count > end) return cursor
                        cursor += count
                    }
                }
            }
            return end
        }

        private fun buildIndex(input: RandomAccessFile, encoding: String, strict: Boolean, valid: () -> Boolean): Index {
            val entries = ArrayList<Heading>()
            val blocks = ArrayList<Block>()
            val decoder = Charset.forName(encoding).newDecoder()
            if (!strict) decoder.onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
            val bytes = ByteArray(BLOCK)
            val line = StringBuilder()
            val length = input.length()
            var pos = 0L
            var at = 0
            var controls = 0
            var dropLf = false
            var lineStart = 0
            var sectionStart = 0
            var firstWords = ""
            var hasText = false
            fun start(offset: Int, name: String) {
                if (entries.lastOrNull()?.start == offset) entries.removeAt(entries.lastIndex)
                entries.add(Heading(offset, name.ifBlank { msg(R.string.reader_section, entries.size + 1) }))
                sectionStart = offset
            }
            fun endLine() {
                if (line.isNotEmpty()) {
                    val label = line.toString().trim()
                    if (label.isNotBlank()) {
                        if (firstWords.isEmpty()) firstWords = label.take(48)
                        val recognized = entries.size < MAX_HEADINGS && line.length <= 100 && heading.containsMatchIn(label)
                        if (recognized) {
                            if (entries.isEmpty() && hasText) start(0, firstWords)
                            start(if (hasText || entries.isNotEmpty()) lineStart else 0, label)
                        }
                        hasText = true
                    }
                }
                line.setLength(0)
            }
            while (pos < length) {
                if (!valid()) throw Stopped()
                input.seek(pos)
                val size = minOf(length - pos, BLOCK.toLong()).toInt()
                input.readFully(bytes, 0, size)
                val used = if (pos + size == length) size else completePrefix(bytes, encoding)
                val raw = decoder.decode(ByteBuffer.wrap(bytes, 0, used)).toString()
                blocks.add(Block(pos, used, at, dropLf))
                val text = normalise(raw, pos == 0L, dropLf)
                dropLf = raw.endsWith('\r')
                pos += used
                for (c in text) {
                    if (at - sectionStart >= SECTION && !c.isLowSurrogate()) {
                        if (entries.isEmpty()) start(0, firstWords)
                        start(at, "")
                        line.setLength(0)
                        lineStart = at
                    }
                    if (c == '\n') {
                        endLine()
                        lineStart = at + 1
                    } else {
                        if (c == '\u0000') throw IllegalArgumentException(msg(R.string.binary_or_encoding))
                        if (c < ' ' && c != '\t') controls++
                        if (line.length <= 100) line.append(c)
                    }
                    at++
                }
            }
            endLine()
            require(controls <= at / 30 + 1) { msg(R.string.binary_or_encoding) }
            if (entries.isEmpty()) start(0, firstWords)
            return Index(encoding, blocks, entries, at)
        }
    }

    /** Reuse the private snapshot when a different character set is selected. */
    @Synchronized fun recode(encoding: String, valid: () -> Boolean) {
        val updated = scan(source, encoding, valid)
        if (!valid()) throw Stopped()
        index = updated
    }

    @Synchronized override fun chapter(index: Int, valid: () -> Boolean): PreviewDocument {
        if (!valid()) throw Stopped()
        source.check()
        val info = this.index
        val from = info.entries[index].start
        val to = info.entries.getOrNull(index + 1)?.start ?: info.end
        val value = StringBuilder(to - from)
        val charset = Charset.forName(info.encoding)
        RandomAccessFile(source.path, "r").use { input ->
            for ((i, block) in info.blocks.withIndex()) {
                if (block.at >= to) break
                if ((info.blocks.getOrNull(i + 1)?.at ?: info.end) <= from) continue
                if (!valid()) throw Stopped()
                input.seek(block.start)
                val bytes = ByteArray(block.length)
                input.readFully(bytes)
                val text = normalise(String(bytes, charset), i == 0, block.dropLf)
                value.append(text, (from - block.at).coerceAtLeast(0), minOf(to - block.at, text.length))
            }
        }
        source.check()
        if (!valid()) throw Stopped()
        return PreviewDocument("TXT · " + info.encoding, TextPreview.pages(value.toString()))
    }

    override fun pictures(page: PreviewPage, valid: () -> Boolean, consume: (BookPicture, ByteArray) -> Unit) = Unit
    override fun close() = source.close()
}
