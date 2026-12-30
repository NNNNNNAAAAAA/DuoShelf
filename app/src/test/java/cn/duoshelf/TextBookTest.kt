package cn.duoshelf

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset

class TextBookTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    private fun open(input: ByteArray, encoding: String = ""): TextBook {
        val path = folder.newFile().apply { writeBytes(input) }
        return TextBook.open(PreparedDocument(path, null), encoding) { true }
    }

    private fun TextBook.whole() = chapters.indices.joinToString("") {
        chapter(it) { true }.pages.joinToString("") { page -> page.text }
    }

    @Test fun readsBeyondPreviewLimitAndKeepsChapterHeadings() {
        val expected = (1..360).joinToString("") { "第" + it + "章 水边\n" + "纸船慢慢漂向下游。\n".repeat(90) }
        val bytes = expected.toByteArray()
        assertTrue(bytes.size > TextPreview.BYTES)
        open(bytes).use { book ->
            assertEquals(360, book.chapters.size)
            assertEquals("第360章 水边", book.chapters.last().label)
            assertTrue(book.chapter(359) { true }.pages.first().text.startsWith("第360章 水边"))
            assertEquals(expected, book.whole())
        }
    }

    @Test fun byteBoundariesDoNotDependOnDecoderUnderflowBehavior() {
        for ((encoding, glyph) in listOf("UTF-8" to "界", "UTF-8" to "🌱", "Big5" to "漢",
            "GB18030" to "花", "GB18030" to "𠀀", "UTF-16LE" to "🌱", "UTF-16BE" to "🌱")) {
            val charset = Charset.forName(encoding)
            val prefix = "A".repeat(12).toByteArray(charset)
            val bytes = glyph.toByteArray(charset)
            for (extra in 1 until bytes.size) {
                if (encoding.startsWith("UTF-16") && extra % 2 == 1) continue
                assertEquals(encoding, prefix.size, TextBook.completePrefix(prefix + bytes.copyOf(extra), encoding))
            }
            assertEquals(encoding, prefix.size + bytes.size, TextBook.completePrefix(prefix + bytes, encoding))
        }
    }

    @Test fun automaticDecodingAndManualOverrideUseSameSource() {
        val chinese = "汉字及标点，第二段落。\n"
        val input = "X".repeat(70_000) + "\n第一章\n" + chinese.repeat(1000)
        open(input.toByteArray(Charset.forName("GB18030"))).use { book ->
            assertEquals(input, book.whole())
            assertTrue(book.chapter(0) { true }.note.contains("GB18030"))
            book.recode("ISO-8859-1") { true }
            assertFalse(book.whole().contains(chinese))
            book.recode("GB18030") { true }
            assertEquals(input, book.whole())
        }
        val big5 = "清晨的湖邊，水鳥在散步。\n".repeat(4000)
        open(big5.toByteArray(Charset.forName("Big5")), "Big5").use { assertEquals(big5, it.whole()) }
    }

    @Test fun utf16BothOrdersAndUtf8SurrogatesAcrossBlocks() {
        for (encoding in listOf("UTF-8", "UTF-16LE", "UTF-16BE")) {
            val text = "a".repeat(if (encoding == "UTF-8") 65532 else 32766) +
                "🙂\r\n第二章 正文\r" + "文字🌱".repeat(22_000) + "\r\nend"
            open(("\uFEFF" + text).toByteArray(Charset.forName(encoding))).use { book ->
                assertEquals(encoding, text.replace("\r\n","\n").replace('\r','\n'), book.whole())
                for (i in book.chapters.indices) for (page in book.chapter(i) { true }.pages) {
                    assertFalse(page.text.first().isLowSurrogate())
                    assertFalse(page.text.last().isHighSurrogate())
                }
            }
        }
    }

    @Test fun crLfAndChapterExactlyAtBlockBoundaryLoseNoText() {
        val expected = "a".repeat(65535) + "\r\nChapter IV\nNew page\n" +
            "Kapitel 5\nNeu\nCapítulo 6\nHola\nГлава 7\nПример\nРозділ 8\nОстанній"
        open(expected.toByteArray()).use { book ->
            assertEquals(expected.replace("\r\n", "\n"), book.whole())
            assertEquals(6, book.chapters.size)
            assertEquals("Chapter IV", book.chapters[1].label)
        }
    }

    @Test fun cancellationAndBinaryInputDiscardTemporaryFile() {
        fun attempt(bytes: ByteArray, valid: () -> Boolean): Throwable? {
            val file = folder.newFile().apply { writeBytes(bytes) }
            val error = runCatching { TextBook.open(PreparedDocument(file, null), "", valid) }.exceptionOrNull()
            assertFalse(file.exists())
            return error
        }
        var checks = 0
        assertTrue(attempt("a".repeat(150_000).toByteArray()) { ++checks < 3 } is Stopped)
        assertTrue(attempt(byteArrayOf(65,0,66)) { true } is IllegalArgumentException)
        open(ByteArray(0)).use { book ->
            assertEquals(1, book.chapters.size)
            assertEquals(msg(R.string.no_text), book.whole())
        }
    }
}
