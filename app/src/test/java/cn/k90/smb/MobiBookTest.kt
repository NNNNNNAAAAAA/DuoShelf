package cn.k90.smb

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

class MobiBookTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    private fun data(vararg n: Int) = ByteArray(n.size) { n[it].toByte() }
    private fun variable(value: Int): ByteArray = when {
        value < 128 -> data(value or 128)
        else -> data(value ushr 7, (value and 127) or 128)
    }

    private fun index(tags: ByteArray, vararg entries: Pair<String, ByteArray>, names: Boolean = false): List<ByteArray> {
        val meta = ByteBuffer.allocate(80 + tags.size).apply {
            put("INDX".toByteArray())
            putInt(4, 64)
            putInt(24, 1)
            putInt(52, if (names) 1 else 0)
            position(64)
            put("TAGX".toByteArray())
            putInt(tags.size + 16)
            putInt(1)
            put(tags)
            put(data(0,0,0,1))
        }
        val table = ByteBuffer.allocate(1024)
        table.put("INDX".toByteArray())
        table.putInt(24, entries.size)
        table.position(64)
        val points = entries.map { (key, bytes) ->
            val start = table.position()
            table.put(key.length.toByte()).put(key.toByteArray()).put(bytes)
            start
        }
        table.putInt(20, table.position())
        table.put("IDXT".toByteArray())
        points.forEach { table.putShort(it.toShort()) }
        return listOf(meta.array(), table.array().copyOf(table.position()))
    }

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
        val start = 80 + rows.size * 8
        val db = ByteBuffer.allocate(start + rows.sumOf { it.size })
        db.position(60)
        db.put("BOOKMOBI".toByteArray())
        db.putShort(76, rows.size.toShort())
        db.position(start)
        rows.forEachIndexed { index, bytes ->
            db.putInt(78 + index * 8, db.position())
            db.put(bytes)
        }
        return folder.newFile().also { it.writeBytes(db.array()) }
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
