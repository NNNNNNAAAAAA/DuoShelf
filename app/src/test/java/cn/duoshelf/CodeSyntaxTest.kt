package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test

class CodeSyntaxTest : LocalizedTest() {
    private fun tokens(name: String, raw: String): List<Pair<CodeTone, String>> {
        val page = TextPreview.decode(raw.toByteArray(), false, name = name).pages.single()
        assertEquals(raw, page.text)
        return page.code.map { it.tone to page.text.substring(it.start, it.end) }
    }

    @Test fun preserveTransportStreamsAndRecognizeSources() {
        for (f in listOf("movie.ts", "录影.MTS")) {
            assertFalse(canPreviewDocument(f))
            assertEquals("video/mp2t", mediaType(f))
            assertTrue(CodeSyntax.ambiguous(f))
            assertEquals("TypeScript", CodeSyntax.language(f))
        }
        for (f in listOf("types.d.ts", "view.tsx", "Demo.kt", "build.gradle.kts", "script.ps1", "data.json",
            "x.sh", "style.css", "test.CS", "query.sql", "app.mjs", "a.cpp", "a.py", "main.rs", "test.go",
            "Dockerfile", "Makefile", "config.yaml", "foo.swift", "thing.vue")) {
            assertTrue(f, canPreviewDocument(f))
            assertNotNull(f, CodeSyntax.language(f))
        }
        assertTrue(tokens("story.txt", "val text = 42").isEmpty())
        assertFalse(TextPreview.supports("image.kt.part"))
    }

    @Test fun stringEscapesCommentsAndNumbers() {
        val source = "val title = \"hello \\\" // 中文\" // comment\nfun read() = 0xff + 3.2e-5"
        val tokens = tokens("Sample.KT", source)
        assertTrue(CodeTone.STRING to "\"hello \\\" // 中文\"" in tokens)
        assertTrue(CodeTone.KEYWORD to "fun" in tokens)
        assertTrue(CodeTone.CALL to "read" in tokens)
        assertTrue(CodeTone.COMMENT to "// comment" in tokens)
        assertTrue(CodeTone.NUMBER to "0xff" in tokens)
        assertTrue(CodeTone.NUMBER to "3.2e-5" in tokens)
        assertEquals(1, tokens.count { it.first == CodeTone.COMMENT })
        assertTrue(CodeTone.COMMENT to "# 环境" in tokens("a.py", "n = 2 // 1 # 环境"))
        assertTrue(CodeTone.COMMENT to "-- test" in tokens("a.sql", "SELECT 'x' FROM t -- test"))
        assertTrue(CodeTone.COMMENT to "--[[one\ntwo]]" in tokens("a.lua", "--[[one\ntwo]]"))
    }

    @Test fun markupAndDataAreNeverRenderedAsCode() {
        val xml = tokens("file.html", "<!-- test --><a href=\"link\">text</a>")
        assertEquals(listOf(CodeTone.COMMENT, CodeTone.TAG, CodeTone.KEY, CodeTone.STRING, CodeTone.TAG),
            xml.map { it.first })
        val json = tokens("config.json", "{\"中文\" : \"name\", \"ok\": true, \"amount\": 4}")
        assertTrue(CodeTone.KEY to "\"中文\"" in json)
        assertTrue(CodeTone.STRING to "\"name\"" in json)
        assertTrue(CodeTone.KEYWORD to "true" in json)
        assertTrue(CodeTone.KEY to "path" in tokens("file.yaml", "path: value"))
    }

    @Test fun commentsAndStringsSpanPagesWithoutDamagingUnicodeOrText() {
        val value = "/*" + "书".repeat(12_000) + "*/\nval s = \"\"\"" + "🌿".repeat(7000) + "\"\"\""
        val doc = TextPreview.decode(value.toByteArray(), false, name = "Test.kt")
        assertTrue(doc.pages.size >= 3)
        assertEquals(value, doc.pages.joinToString("") { it.text })
        assertEquals(CodeTone.COMMENT, doc.pages[1].code.first().tone)
        assertEquals(CodeTone.STRING, doc.pages.last().code.first().tone)
        for (page in doc.pages) for (span in page.code) {
            assertTrue(span.start >= 0 && span.start < span.end && span.end <= page.text.length)
            assertFalse(page.text[span.start].isLowSurrogate())
            assertFalse(page.text[span.end - 1].isHighSurrogate())
        }
    }

    @Test fun boundedWorkOnMinifiedAndMalformedInput() {
        val doc = TextPreview.decode("1,".repeat(TextPreview.BYTES / 2).toByteArray(), true, name = "data.json")
        assertEquals(TextPreview.BYTES, doc.pages.sumOf { it.text.length })
        assertTrue(doc.pages.all { it.code.size in 1..1200 })
        assertTrue(tokens("a.kt", "/* unterminated").single().first == CodeTone.COMMENT)
        val data = "val x = \"中文\"".toByteArray(charset("GB18030"))
        val page = TextPreview.decode(data, false, "GB18030", "app.kt").pages.single()
        assertEquals("val x = \"中文\"", page.text)
        assertEquals(CodeTone.STRING, page.code.last().tone)
    }
}
