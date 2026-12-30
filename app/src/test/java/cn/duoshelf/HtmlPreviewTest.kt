package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.Charset

class HtmlPreviewTest : LocalizedTest() {
    private val source = """<!doctype html><html><head><title>测试</title></head><body><p id="a">Добрий день 🌍</p></body></html>"""
    private fun read(raw: String, name: String = "report.html") =
        TextPreview.decode(raw.toByteArray(), false, name = name)

    @Test fun recognizesWebDocumentsAndKeepsTemplatesAndPlainTextAsSource() {
        for (name in listOf("report.HTML", "中文.HtM", "index.xhtml")) {
            assertTrue(HtmlPreview.supports(name))
            assertTrue(canPreviewDocument(name))
            assertEquals(msg(R.string.preview_web), openLabel(name))
            val document = read(source, name)
            assertTrue(document.html!!.endsWith(source))
            assertEquals(source, document.pages.single().text)
            assertTrue(document.pages.single().code.any { it.tone == CodeTone.TAG })
        }
        for (name in listOf("a.vue", "example.svelte", "code.xml", "raw.txt", "a.html.txt")) {
            assertFalse(HtmlPreview.supports(name))
            assertNull(read(source, name).html)
        }
        assertEquals("text/html", mediaType("page.htm"))
        assertEquals("application/xhtml+xml", mediaType("index.XHTML"))
        assertEquals("html", incomingExtension("Text/HTML; charset=utf-8"))
        assertEquals("xhtml", incomingExtension("application/xhtml+xml"))
    }

    @Test fun stylesAndScriptsUseTheirOwnSyntaxAndLeaveFollowingMarkupIntact() {
        val raw = """<STYLE>p { color: red; }</style><script type="module">const n = 7; if (n < 10) show("ok");</SCRIPT><p>🌍</p>"""
        val part = read(raw).pages.single()
        val tokens = part.code.map { it.tone to part.text.substring(it.start, it.end) }
        assertEquals(raw, part.text)
        assertTrue(CodeTone.KEY to "color" in tokens)
        assertTrue(CodeTone.KEYWORD to "const" in tokens)
        assertTrue(CodeTone.CALL to "show" in tokens)
        assertTrue(CodeTone.STRING to "\"ok\"" in tokens)
        assertEquals(listOf("STYLE", "style", "script", "SCRIPT", "p", "p"),
            tokens.filter { it.first == CodeTone.TAG }.map { it.second })
        val long = "<script>/*" + "L".repeat(9000) + "*/ const text = '</scripture>';</script><i>tail</i>"
        val pages = read(long).pages
        assertEquals(long, pages.joinToString("") { it.text })
        assertEquals(CodeTone.COMMENT, pages.last().code.first().tone)
        assertEquals(CodeTone.TAG, pages.last().code.last().tone)
        val unfinished = read("<script>const text = 'unfinished';").pages.single()
        assertTrue(unfinished.code.any { it.tone == CodeTone.KEYWORD })
    }

    @Test fun offlinePolicyPrecedesAnyInputAndIsAbsentFromOriginalSource() {
        val raw = """<base href="https://other.invalid"><script>document.title="changed"</script><iframe></iframe>"""
        val document = read(raw)
        val head = document.html!!.removeSuffix(raw)
        for (policy in listOf("Content-Security-Policy", "default-src 'none'", "script-src 'none'",
            "img-src data:", "style-src 'unsafe-inline'", "base-uri 'none'", "form-action 'none'",
            "frame-src 'none'", "object-src 'none'", "no-referrer")) assertTrue(policy, policy in head)
        assertFalse(head.contains("other.invalid"))
        assertTrue(":root iframe" in head && "display:none!important" in head)
        assertEquals(raw, document.pages.single().text)
    }

    @Test fun recognizesLegacyHtmlCharsetsWithoutOverridingTheReaderOrBom() {
        val gb = """<META http-equiv="Content-Type" content="text/html; charset=gb2312"><p>葱油拌面</p>"""
        val doc = TextPreview.decode(gb.toByteArray(Charset.forName("GB18030")), false, name = "a.htm")
        assertTrue(doc.html!!.endsWith(gb))
        assertTrue(doc.note.contains("GB18030"))
        val ru = "<meta charset='Windows-1251'>Привет"
        val bytes = ru.toByteArray(Charset.forName("windows-1251"))
        assertEquals(ru, TextPreview.decode(bytes, false, name = "a.htm").pages.single().text)
        assertEquals(ru, TextPreview.decode(ru.toByteArray(), false, "UTF-8", "a.htm").pages.single().text)
        assertEquals(ru, read("\uFEFF$ru").pages.single().text)
        assertNull(HtmlPreview.charset((" ".repeat(1024) + ru).toByteArray()))
        assertNull(HtmlPreview.charset("<meta charset='unknown-value'>".toByteArray()))
    }

    @Test fun maximumLengthSingleLineIncludingPartialLastUtf8CodePoint() {
        val content = "x".repeat(HtmlPreview.BYTES - 2)
        val data = (content + "🌍").toByteArray().copyOf(HtmlPreview.BYTES)
        val doc = TextPreview.decode(data, true, name = "minified.htm")
        assertTrue(doc.html!!.endsWith(content))
        assertTrue(doc.note.contains("UTF-8"))
        assertEquals(content.length, doc.pages.sumOf { it.text.length })
        assertTrue(doc.pages.all { it.text.length <= TextPreview.PAGE })
    }

    @Test fun longDocumentsAreBoundedAndSourcePagesPreserveCharacters() {
        val raw = ("A".repeat(TextPreview.PAGE - 1) + "🌿\n" + source).repeat(35)
        assertTrue(raw.toByteArray().size > TextPreview.BYTES)
        val doc = read(raw)
        assertEquals(raw, doc.pages.joinToString("") { it.text })
        assertTrue(doc.pages.all { !it.text.last().isHighSurrogate() && it.text.length <= TextPreview.PAGE })
        assertTrue(doc.html!!.endsWith(raw))
        val partial = TextPreview.decode(raw.toByteArray(), true, name = "file.html")
        assertTrue(partial.note.contains(msg(R.string.html_truncated)))
        assertTrue(runCatching { read(raw, "file.txt") }.exceptionOrNull() is IllegalArgumentException)
        val oversized = ByteArray(HtmlPreview.BYTES + 1)
        assertTrue(runCatching { TextPreview.decode(oversized, false, name = "a.htm") }.exceptionOrNull() is IllegalArgumentException)
        assertEquals("   ", read("   ").pages.single().text)
    }
}
