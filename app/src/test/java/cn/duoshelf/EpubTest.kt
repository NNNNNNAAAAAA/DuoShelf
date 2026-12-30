package cn.duoshelf

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    private fun sample(
        first: String = "<h1>开篇</h1><p>星光&nbsp;点点</p>",
        second: String = "<p>后记</p>", ncx: Boolean = false,
        encrypted: String? = null, toc: String? = null,
        prefix: String = "<!DOCTYPE html>", withIntro: Boolean = false
    ): File {
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            fun part(path: String, data: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(data.toByteArray())
                zip.closeEntry()
            }
            part("mimetype", "application/epub+zip")
            part("META-INF/container.xml", """<container><rootfiles>
                <rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/>
                </rootfiles></container>""")
            val navigation = if (ncx) """<item id="toc" href="toc.ncx" media-type="application/x-dtbncx+xml"/>"""
                else """<item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>"""
            part("OEBPS/package.opf", """<package xmlns:dc="http://purl.org/dc/elements/1.1/">
                <metadata><dc:title>  城市与星空 </dc:title><dc:creator>示例作者</dc:creator></metadata>
                <manifest>
                <item id="second" href="text/second.xhtml" media-type="application/xhtml+xml"/>
                <item id="first" href="text/%E7%AC%AC%E4%B8%80%20%2B.xhtml" media-type="application/xhtml+xml"/>
                <item id="img" href="pics/night+.png" media-type="image/png"/>
                <item id="appendix" href="extra.xhtml" media-type="application/xhtml+xml"/>
                $navigation</manifest>
                <spine toc="toc"><itemref idref="first"/><itemref idref="second"/>
                <itemref idref="appendix" linear="no"/></spine></package>""")
            if (ncx) part("OEBPS/toc.ncx", """<ncx><navMap><navPoint>
                <navLabel><text>夜色</text></navLabel><content src="text/第一%20+.xhtml#top"/>
                <navPoint><navLabel><text>余韵</text></navLabel><content src="text/second.xhtml"/></navPoint>
                </navPoint></navMap></ncx>""")
            else part("OEBPS/nav.xhtml", toc ?: """<html xmlns:epub="http://www.idpf.org/2007/ops"><body>
                <nav epub:type="landmarks"><a href="text/second.xhtml">忽略</a></nav>
                <nav epub:type="toc"><ol><li><a href="text/第一%20+.xhtml">夜<span>色</span></a></li>
                <li><a href="text/second.xhtml#part">余韵</a></li></ol></nav></body></html>""")
            part("OEBPS/text/第一 +.xhtml", prefix + """<html><head><title>测试头</title></head>
                <body>$first</body></html>""")
            part("OEBPS/text/second.xhtml", "<html><body>$second</body></html>")
            part("OEBPS/pics/night+.png", "local bytes")
            if (withIntro) part("OEBPS/extra.xhtml", "<html><body>非线性附录</body></html>")
            if (encrypted != null) part("META-INF/encryption.xml",
                """<encryption><CipherData><CipherReference URI="$encrypted"/></CipherData></encryption>""")
        }
        return file
    }

    // JVM tests exercise a prepared cache file. Android instrumentation checks real Os.lstat metadata.
    private fun File.open() = EpubBook.open(PreparedDocument(this, null)) { true }

    @Test fun spineAndNavigationWorkInBothGenerations() {
        for (old in listOf(false, true)) sample(ncx = old, withIntro = true).open().use { book ->
            assertEquals("城市与星空", book.publication.title)
            assertEquals("示例作者", book.publication.author)
            assertEquals(listOf("夜色", "余韵"), book.chapters.map { it.label })
            val first = book.chapter(0) { true }.pages.single()
            assertTrue(first.text.contains("开篇") && first.text.contains("星光 点点"))
            assertFalse(first.text.contains("测试头"))
            assertEquals("后记", book.chapter(1) { true }.pages.single().text)
        }
    }

    @Test fun malformedOptionalNavigationCanStillUseSpine() {
        sample(toc = "<html><nav>").open().use { book ->
            assertEquals("第 1 章", book.chapters.first().label)
            assertEquals("后记", book.chapter(1) { true }.pages.single().text)
        }
    }

    @Test fun declaredImageOnlyAndSkippedActiveContent() {
        sample("""<p>雪山</p><script>bad()</script><style>body{color:red}</style>
            <p hidden="hidden">隐藏</p><div aria-hidden="true">暗藏</div><iframe>外部脚本</iframe>
            <img src="../pics/night+.png" alt="本地图"/><img src="https://invalid.example/photo" alt="外图"/>
            <img src="../text/second.xhtml"/><p>正文<a href="file:///ignored">文字</a></p>""").open().use { book ->
            val page = book.chapter(0) { true }.pages.single()
            for (bad in listOf("bad()", "body{", "隐藏", "暗藏", "外部脚本", "file:///")) assertFalse(page.text.contains(bad))
            assertTrue(page.text.contains("正文文字"))
            val img = page.pictures.single()
            assertEquals("〔本地图〕", page.text.substring(img.start, img.end))
            var loaded = 0
            book.pictures(page, { true }) { _, bytes ->
                assertEquals("local bytes", bytes.toString(Charsets.UTF_8)); loaded++
            }
            assertEquals(1, loaded)
        }
    }

    @Test fun internalPathsStayInTheContainerAndKeepLiteralPlus() {
        assertEquals("photos/图 +.jpg", epubPath("x/content.xhtml", "../photos/图%20+.jpg#s"))
        assertEquals("OPS/a%20b.jpg", epubPath("OPS/t.html", "a%2520b.jpg"))
        for (path in listOf("../../escape", "%2e%2e/%2E%2e/item", "/top", "//host/file", "file:x", "data:x",
            "x%2Fy", "%5citem", "%00", "bad%GG", "http://example.invalid", "#chapter", "x%3afile")) {
            assertNull(path, epubPath("x/body.xhtml", path))
        }
    }

    @Test fun usualDoctypesAcceptedButDeclarationsRefused() {
        sample(prefix = """<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN" "http://example.invalid/dtd">""")
            .open().use { assertTrue(it.chapter(0) { true }.pages.first().text.contains("星光")) }
        sample(prefix = """<!DOCTYPE html [<!ENTITY x "no">]>""").open().use { book ->
            assertThrows(IllegalArgumentException::class.java) { book.chapter(0) { true } }
            assertEquals("后记", book.chapter(1) { true }.pages.first().text)
        }
        assertThrows(IllegalArgumentException::class.java) { normalizeEpubXml("<!DOCTYPE html [ ]><html/>") }
    }

    @Test fun encryptedBodyIsRejectedButAnObfuscatedFontDoesNotBlockText() {
        assertThrows(IllegalArgumentException::class.java) { sample(encrypted = "OEBPS/text/second.xhtml").open() }
        sample(encrypted = "OEBPS/fonts/face.ttf").open().use { assertEquals(2, it.chapters.size) }
    }

    @Test fun textIsBoundedWithIntactSurrogates() {
        sample("<p>" + "文".repeat(7999) + "📖" + "字".repeat(300000) + "</p>").open().use { book ->
            val result = book.chapter(0) { true }
            assertTrue(result.note.contains("256"))
            assertTrue(result.pages.size > 2)
            result.pages.forEach { assertFalse(it.text.last().isHighSurrogate() || it.text.first().isLowSurrogate()) }
            assertTrue(result.pages.joinToString("") { it.text }.contains("📖"))
        }
    }

    @Test fun largeInlinePayloadAndCorruptChaptersDoNotPreventReachingOtherChapters() {
        for (raw in listOf("<p>", "字".repeat(710000))) {
            sample(raw).open().use { book ->
                assertThrows(Exception::class.java) { book.chapter(0) { true } }
                assertEquals("后记", book.chapter(1) { true }.pages.single().text)
            }
        }
    }

    @Test fun cancelledReaderAndTempCleanup() {
        val original = sample()
        PreparedDocument(original, original.entry().item).close()
        assertTrue(original.exists())
        val file = sample()
        file.open().use { book ->
            assertThrows(Stopped::class.java) { book.chapter(0) { false } }
        }
        assertFalse(file.exists())
        val cache = sample()
        EpubBook.open(PreparedDocument(cache, null)) { true }.use { assertTrue(cache.exists()) }
        assertFalse(cache.exists())
        val interrupted = sample()
        assertThrows(Stopped::class.java) { EpubBook.open(PreparedDocument(interrupted, null)) { false } }
        assertFalse(interrupted.exists())
    }
}
