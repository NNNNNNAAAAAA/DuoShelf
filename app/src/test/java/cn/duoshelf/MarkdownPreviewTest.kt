package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.Charset

class MarkdownPreviewTest : LocalizedTest() {
    private fun read(text: String, name: String = "旅程.md") =
        TextPreview.decode(text.toByteArray(), false, name = name)
    private fun layout(text: String) = requireNotNull(read(text).html).substringAfter("<main>")

    @Test fun recognizesDocumentsAndIncomingMarkdownWithoutTreatingThemAsHtml() {
        for (name in listOf("📘.md", "README.MARKDOWN", "a.MDown", "a.mkd", "a.mkdn", "a.html.md")) {
            assertFalse(HtmlPreview.supports(name))
            assertTrue(TextPreview.hasLayout(name))
            assertTrue(canPreviewDocument(name))
            assertEquals(msg(R.string.preview_markdown), openLabel(name))
            assertEquals("text/markdown", mediaType(name))
            assertEquals("Markdown", CodeSyntax.language(name))
            assertTrue(read("# Heading", name).html!!.contains("<h1>Heading</h1>"))
        }
        assertEquals("md", incomingExtension("Text/Markdown; charset=utf-8"))
        assertEquals("md", incomingExtension("TEXT/X-MARKDOWN"))
        assertNull(read("# Title", "notes.txt").html)
        assertFalse(TextPreview.hasLayout("a.md.txt"))
    }

    @Test fun headingsListsAndInlineSyntaxRenderWithoutChangingSource() {
        val text = "# 旅行 & 摄影\n\n**加粗** *斜体* ~~去掉~~ `a<b`\n\n> 引用\n\n1. 一\n   - 二\n\n---\n"
        val body = layout(text)
        for (part in listOf("<h1>旅行 &amp; 摄影</h1>", "<strong>加粗</strong>", "<em>斜体</em>",
            "<del>去掉</del>", "<code>a&lt;b</code>", "<blockquote>", "<ol>", "<ul>", "<hr")) {
            assertTrue("$part in $body", body.contains(part))
        }
        val source = read(text).pages.single()
        assertEquals(text, source.text)
        assertTrue(source.code.first().let { it.start == 0 && it.tone == CodeTone.KEYWORD })
        assertTrue(source.code.any { it.tone == CodeTone.STRING })
        assertTrue(source.code.any { it.tone == CodeTone.COMMENT })
    }

    @Test fun gfmTablesAndTasksAreReadableAndInert() {
        val body = layout("| 路段 | 长度 |\n| :--- | ---: |\n| 南湾 | 6 km |\n\n- [x] 记录\n- [ ] 保存\n")
        for (part in listOf("<table>", "<thead>", "<tbody>", "南湾", "6 km", "☑", "☐")) {
            assertTrue("$part in $body", body.contains(part))
        }
        assertFalse(body.contains("<input"))
    }

    @Test fun oldWebViewsHideOnlyTaskBulletsInTightLooseAndNestedLists() {
        val html = read("- [x] done\n- plain\n  - [ ] nested\n\n# Title\n\n- [ ] loose\n\n- normal").html!!
        assertFalse(html.contains(":has("))
        assertTrue(html.contains("li.task-row{list-style:none}"))
        assertTrue(html.contains(".link,.task,h2,.STRING{color:var(--accent)}"))
        assertEquals(3, html.split("""<li class="task-row">""").size - 1)
        assertEquals(2, html.split("<li>").size - 1)
    }

    @Test fun escapesRawHtmlAndNeverEmitsLinkDestinationsOrImageSources() {
        val doc = read("""<script>window.alert(1)</script>

<a href="danger">文字</a>

[链接](https://server.invalid/file) ![封面](../secret.png)
[**点击**](javascript:alert(1)) ![相册](content://secret/image)
""")
        val body = doc.html!!.substringAfter("<main>")
        for (part in listOf("<script", "<a ", "<img", "server.invalid", "../secret", "javascript:", "content://")) {
            assertFalse("$part in $body", body.contains(part))
        }
        assertTrue(body.contains("&lt;script&gt;"))
        assertTrue(body.contains("封面") && body.contains("链接") && body.contains("<strong>点击</strong>"))
        assertTrue(doc.html.startsWith("<!doctype html>"))
        assertTrue(doc.html.contains("default-src 'none'"))
        assertTrue(doc.pages.single().text.contains("content://secret/image"))
    }

    @Test fun codeFencesKeepCharactersAndUseKnownHighlightersOnly() {
        val body = layout("```kotlin\nval n = 5 < 10\n```\n\n~~~other\n</code><iframe>\n~~~")
        assertTrue(body.contains("""<span class="KEYWORD">val</span>"""))
        assertTrue(body.contains("&lt;"))
        assertTrue(body.contains("&lt;/code&gt;&lt;iframe&gt;"))
        assertFalse(body.contains("<iframe>"))
        assertEquals("JavaScript", CodeSyntax.fenceLanguage("js"))
        assertNull(CodeSyntax.fenceLanguage("unknown"))
        val source = read("~~~~\n# Literal\n~~~\ntext\n~~~~\n# Heading\n").pages.single()
        assertEquals(listOf(CodeTone.TAG, CodeTone.STRING, CodeTone.STRING, CodeTone.STRING, CodeTone.TAG,
            CodeTone.KEYWORD), source.code.map { it.tone })
    }

    @Test fun preservesBlankAndMultilingualSourceAndHonorsSizeAndEncoding() {
        assertEquals("  \n", read("  \n").pages.single().text)
        val raw = "# 中文\n你好\n\n" + "Привіт 🌊\n".repeat(2400)
        val doc = read(raw)
        assertTrue(doc.pages.size > 1)
        assertEquals(raw, doc.pages.joinToString("") { it.text })
        val legacy = TextPreview.decode("# 湖畔".toByteArray(Charset.forName("GB18030")), true, name = "旧.md")
        assertTrue(legacy.html!!.contains("<h1>湖畔</h1>"))
        assertTrue(legacy.note.contains(msg(R.string.text_truncated)))
        assertEquals(TextPreview.BYTES, TextPreview.limit("a.md"))
        assertEquals(HtmlPreview.BYTES, TextPreview.limit("a.html"))
        assertThrows(IllegalArgumentException::class.java) {
            TextPreview.decode(ByteArray(TextPreview.BYTES + 1), false, name = "long.md")
        }
    }

    @Test fun extremeTablesAndExcessLinesFallBackToIntactSource() {
        val table = "| a ".repeat(120) + "|\n" + "|---".repeat(120) + "|\n" + "| a |\n".repeat(120)
        for (raw in listOf(table, "# x\n".repeat(25_000), "*a* ".repeat(19_000))) {
            val doc = read(raw)
            assertNull(doc.html)
            assertEquals(raw, doc.pages.joinToString("") { it.text })
            assertTrue(doc.pages.all { it.code.size <= 1200 })
        }
    }
}
