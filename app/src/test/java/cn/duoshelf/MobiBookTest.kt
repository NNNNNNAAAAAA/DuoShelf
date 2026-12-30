package cn.duoshelf

import cn.duoshelf.KindleFixtures.data
import cn.duoshelf.KindleFixtures.index
import cn.duoshelf.KindleFixtures.variable
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

class MobiBookTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    /** Include multibyte text on both sides of two inserts. One label uses a CNCX pool. */
    private fun sample(bad: Boolean = false, corruptToc: Boolean = false): File {
        val prefix = "<html><body><p>甲".toByteArray()
        val middle = "乙".toByteArray()
        val skeleton = prefix + middle + "丙</p></body></html>".toByteArray()
        val first = "先".toByteArray()
        val last = "后".toByteArray()
        val content = skeleton + first + last
        val fragments = index(data(3,1,1,0, 6,2,2,0),
            prefix.size.toString() to data(3,128,128,128 + first.size),
            (prefix.size + first.size + middle.size).toString() to
                data(3,128,128 + if (bad) 1 else first.size,128 + last.size))
        val skeletons = index(data(1,1,3,0, 6,2,12,0),
            "SKEL0000000000" to data(10,130,130,128,128 + skeleton.size,128,128 + skeleton.size))
        val label = "正确章名".toByteArray()
        val titles = index(data(1,1,1,0, 3,1,2,0), "01" to data(3,128,128), names = true)
        if (corruptToc) titles[1][0] = 0
        val head = ByteBuffer.allocate(280).apply {
            putShort(0, 1)
            putInt(4, content.size)
            putShort(8, 1)
            putShort(10, 4096)
            position(16)
            put("MOBI".toByteArray())
            putInt(20, 264)
            putInt(28, 65001)
            putInt(36, 8)
            putInt(244, 6)
            putInt(248, 2)
            putInt(252, 4)
        }
        val rows = listOf(head.array(), content) + fragments + skeletons + titles + listOf(variable(label.size) + label)
        return folder.newFile().also { it.writeBytes(KindleFixtures.database(rows)) }
    }

    @Test fun recognizedNamesTypesAndActions() {
        for (f in listOf("示例.Mobi", "Test.AZW3")) {
            assertTrue(canPreviewDocument(f))
            assertTrue(f.substringAfterLast('.').lowercase() in Category.DOCS.extensions)
            assertTrue(openLabel(f).contains(f.substringAfterLast('.').uppercase()))
        }
        assertEquals("application/x-mobipocket-ebook", mediaType("图册.mobi"))
        assertEquals("application/vnd.amazon.mobi8-ebook", mediaType("图册.azw3"))
        assertFalse(canPreviewDocument("mobi"))
        assertFalse(canPreviewDocument("book.azw3.part"))
    }

    @Test fun assemblyRespectsByteOffsetsAndCncx() {
        val file = sample()
        val bytes = file.readBytes()
        MobiBook.open(PreparedDocument(file, null)) { true }.use { book ->
            assertEquals("正确章名", book.chapters.single().label)
            assertEquals("甲先乙后丙", book.chapter(0) { true }.pages.single().text)
            assertThrows(Stopped::class.java) { book.chapter(0) { false } }
            assertArrayEquals(bytes, file.readBytes())
        }
        assertFalse(file.exists())
    }

    @Test fun brokenLayoutFailsClosedButMissingOptionalTitlesAreTolerated() {
        val bad = sample(bad = true)
        assertThrows(LocalFailure::class.java) { MobiBook.open(PreparedDocument(bad, null)) { true } }
        assertFalse(bad.exists())
        val cancelled = sample()
        assertThrows(Stopped::class.java) { MobiBook.open(PreparedDocument(cancelled, null)) { false } }
        assertFalse(cancelled.exists())
        val noToc = sample(corruptToc = true)
        MobiBook.open(PreparedDocument(noToc, null)) { true }.use {
            assertEquals("甲先乙后丙", it.chapter(0) { true }.pages.single().text)
        }
        assertFalse(noToc.exists())
    }

    @Test fun damagedHuffBoundaryKeepsWholeParagraphsAndTheFollowingChapter() {
        val original = KindleFixtures.database(KindleFixtures.damagedRecords())
        val file = folder.newFile().also { it.writeBytes(original) }
        for (language in listOf("zh", "en", "de", "es", "ru", "uk")) {
            useLanguage(language)
            MobiBook.open(PreparedDocument(file, null, false)) { true }.use { book ->
                assertEquals(listOf("清晨", "傍晚"), book.chapters.map { it.label })
                val first = book.chapter(0) { true }
                assertTrue(first.note.startsWith(msg(R.string.mobi_partial)))
                assertEquals(listOf("清晨", "雾散了。", msg(R.string.mobi_gap), "湖面清澈。"),
                    first.pages.single().text.lines().filter { it.isNotBlank() })
                val last = book.chapter(1) { true }
                assertTrue(last.note.startsWith(msg(R.string.mobi_partial)))
                assertEquals(listOf("傍晚", "落日映在水面。"), last.pages.single().text.lines().filter { it.isNotBlank() })
                assertThrows(Stopped::class.java) { book.chapter(1) { false } }
            }
        }
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun recoveryNeedsOneBoundedGapAndIntactIndexesAndSuffix() {
        fun refused(rows: List<ByteArray>) {
            val file = folder.newFile().also { it.writeBytes(KindleFixtures.database(rows)) }
            assertThrows(LocalFailure::class.java) { MobiBook.open(PreparedDocument(file, null)) { true } }
            assertFalse(file.exists())
        }
        refused(KindleFixtures.damagedRecords(missing = 0))
        refused(KindleFixtures.damagedRecords(missing = 8193))
        refused(KindleFixtures.damagedRecords(splitGap = true))
        refused(KindleFixtures.damagedRecords().apply { this[0][13] = 2 }) // Protected.
        refused(KindleFixtures.damagedRecords().apply { ByteBuffer.wrap(this[0]).putInt(248, -1) })
        refused(KindleFixtures.damagedRecords().apply { this[2][0] = 200.toByte() }) // Unknown HUFF code.
        refused(KindleFixtures.damagedRecords().apply { this[2][0] = 255.toByte() }) // No clean left boundary.
        refused(KindleFixtures.damagedRecords().apply { this[3][0] = 252.toByte() }) // No clean right boundary.
        refused(KindleFixtures.damagedRecords().apply { this[4][2] = 127 }) // Second broken trailer.
        refused(KindleFixtures.damagedRecords().apply { this[6][26] = -1 }) // Invalid UTF-8 before the gap.
        refused(KindleFixtures.damagedRecords().apply { this[7][27]++ }) // FDST disagrees with the layout.
        refused(KindleFixtures.damagedRecords().apply { this[7][27]-- })
    }

    @Test fun hiddenOrAmbiguousGapsCannotDisappearDuringRendering() {
        fun markup(prefix: String, suffix: String): MobiMarkup {
            val bytes = (prefix + "     " + suffix).toByteArray()
            return MobiMarkup(MobiText(bytes, Charsets.UTF_8, 8, "", "", -1, -1, -1, -1,
                missing = prefix.length until prefix.length + 5))
        }
        for (bad in listOf(markup("<p>before</p><script>", "</script><p>after</p>"),
            markup("<p>before", "after</p>"))) {
            assertThrows(LocalFailure::class.java) { bad.chapters(emptyMap()) { true } }
        }
        val longBook = markup("<p>before</p>", "<p>" + "x".repeat(9000) + "</p>")
        var calls = 0
        assertThrows(Stopped::class.java) { longBook.chapters(emptyMap()) { ++calls < 2 } }
    }

    @Test fun longUnmarkedBooksKeepTheEndingAndShortVerseLines() {
        val lines = "春风吹过湖面\n小船驶向岸边\n夜色落在远山\n灯火映入水中"
        val body = "<html><body><p>$lines</p><p>" + "长篇内容".repeat(90_000) + "终章🌿</p></body></html>"
        val markup = MobiMarkup(MobiText(body.toByteArray(), Charsets.UTF_8, 8, "", "", -1, -1, -1, -1))
        val chapters = markup.chapters(emptyMap()) { true }
        assertTrue(chapters.size > 1)
        val all = chapters.joinToString("") { ch ->
            val rendered = markup.render(ch) { true }
            assertFalse(msg(R.string.chapter_truncated) in rendered.note)
            rendered.pages.joinToString("") { it.text }
        }
        assertTrue(lines in all && all.endsWith("终章🌿"))
        assertEquals(90_000, all.count { it == '长' })
        assertFalse('\uFFFD' in all)
    }

    @Test fun textAndLocalIllustrationsOnly() {
        val raw = """<html><head>不展示</head><body><h1>第一章</h1>
            <script>doNotExecute()</script><style>css</style><p>木栈道&nbsp;&amp; &#x1F33F;</p>
            <img recindex=00002><img src="https://invalid.example/photo.png" alt="外部图">
            <mbp:pagebreak/><h1>第二章</h1><p>尾声</p>
            <img src='kindle:embed:000A?mime=image/png'/><img src="kindle:flow:0003?mime=image/svg+xml"/>
            <img src="file:///not-a-file"/><!--comment--></body></html>"""
        val markup = MobiMarkup(MobiText(raw.toByteArray(), Charsets.UTF_8, 6, "书名", "", 4, -1, -1, -1, mapOf(3 to 50)))
        val chapters = markup.chapters(emptyMap()) { true }
        assertEquals(listOf("第一章","第二章"), chapters.map { it.label })
        val first = markup.render(chapters.first()) { true }.pages.single()
        assertEquals(listOf("5"), first.pictures.map { it.path })
        assertTrue("木栈道 & 🌿" in first.text && "外部图" in first.text)
        assertTrue(listOf("doNotExecute", "css", "https:", "不展示").none { it in first.text })
        val last = markup.render(chapters.last()) { true }.pages.single()
        assertEquals(listOf("13", "50"), last.pictures.map { it.path })
        assertFalse("comment" in last.text)
    }
}
