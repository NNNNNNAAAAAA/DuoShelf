package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class IncomingFilesTest : LocalizedTest() {
    @Test fun neverUseAnExternalDisplayNameAsAPathOrAStagingName() {
        for (name in listOf("发票 2026 年.pdf", "café.docx", "コード.kt", "A (1).rar", "100%.txt", ".notes")) {
            assertEquals(name, safeIncomingName(name))
        }
        for (name in listOf("", " ", ".", "..", "../anything", "a\\b", "/tmp/file", "file:stream",
            "x\r\n.exe", "x\u0000y", "a\u202eb.txt", "a\u2066b.txt", "abc.", "abc ", "a|b",
            ".DUOSHELF-RECYCLE", ".duoshelf-stage-x", "DuoShelf-" + "0".repeat(36) + ".part",
            "例".repeat(86))) {
            assertThrows(name, IllegalArgumentException::class.java) { safeIncomingName(name) }
        }
    }

    @Test fun mimeOnlyFallbackDoesNotInventAReaderForUnknownBinaries() {
        assertEquals("pdf", incomingExtension("APPLICATION/PDF"))
        assertEquals("txt", incomingExtension("text/plain; charset=UTF-8"))
        assertEquals("jpg", incomingExtension("image/jpeg"))
        assertEquals("xlsx", incomingExtension(mediaType("data.xlsx")))
        assertEquals("azw3", incomingExtension("application/vnd.amazon.ebook"))
        assertNull(incomingExtension("application/octet-stream"))
        assertNull(incomingExtension("application/../secret"))
    }

    @Test fun boundedPreviewOfAStreamNeedsNeitherASizeNorASecondOpen() {
        val raw = ByteArray(10003) { it.toByte() }
        val stream = object : ByteArrayInputStream(raw) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(3, len))
        }
        assertArrayEquals(raw.copyOf(1000), stream.previewPrefix(1000) { true })
        assertEquals(9003, stream.available())
        assertThrows(Stopped::class.java) { stream.previewPrefix(100) { false } }
        assertArrayEquals(raw.copyOfRange(1000, raw.size), stream.previewPrefix(20000) { true })
    }

    @Test fun manifestLimitsViewsAndKeepsTheFolderResultInternal() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val activities = doc.getElementsByTagName("activity")
        val list = (0 until activities.length).map { activities.item(it) as org.w3c.dom.Element }
        val exported = list.filter { it.getAttribute("android:exported") == "true" }.map { it.getAttribute("android:name") }
        assertEquals(setOf(".MainActivity", ".IncomingActivity"), exported.toSet())
        val receiver = list.single { it.getAttribute("android:name") == ".IncomingActivity" }
        val declared = receiver.getElementsByTagName("intent-filter")
        fun String.attr(element: org.w3c.dom.Element, name: String): Set<String> {
            val tags = element.getElementsByTagName(this)
            return (0 until tags.length).mapNotNull { tags.item(it).attributes.getNamedItem("android:$name")?.nodeValue }.toSet()
        }
        val filters = (0 until declared.length).map { declared.item(it) as org.w3c.dom.Element }
        val view = filters.single { "android.intent.action.VIEW" in "action".attr(it, "name") }
        assertEquals(setOf("content"), "data".attr(view, "scheme"))
        val types = "data".attr(view, "mimeType")
        assertTrue(types.containsAll(listOf("text/*", "image/*", "application/pdf", "application/epub+zip", "application/zip")))
        assertFalse(types.any { it.startsWith("video/") || it.startsWith("audio/") || it == "*/*" })
        for (action in listOf("SEND", "SEND_MULTIPLE")) {
            val filter = filters.single { "android.intent.action.$action" in "action".attr(it, "name") }
            assertEquals(setOf("*/*"), "data".attr(filter, "mimeType"))
        }
    }
}
