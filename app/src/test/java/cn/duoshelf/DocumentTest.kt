package cn.duoshelf

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocumentTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    @Test fun textBomsLegacyAndExplicit() {
        val sample = "相册 / 中文\nabc，123"
        for (enc in listOf("UTF-8", "UTF-16LE", "UTF-16BE")) {
            val data = ("\uFEFF" + sample).toByteArray(Charset.forName(enc))
            val doc = TextPreview.decode(data, false)
            assertTrue(doc.note.contains(enc))
            assertEquals(sample, doc.pages.single().text)
        }
        val gbk = sample.toByteArray(Charset.forName("GBK"))
        assertEquals(sample, TextPreview.decode(gbk, false).pages.single().text)
        val traditional = "測試文字"
        val bytes = traditional.toByteArray(Charset.forName("Big5"))
        assertEquals(traditional, TextPreview.decode(bytes, false, "Big5").pages.single().text)
        assertThrows(IllegalArgumentException::class.java) { TextPreview.decode(byteArrayOf(65,0,66,0), false) }
    }

    @Test fun boundedPagesAndCutUnicode() {
        val whole = "译".repeat(90_000).toByteArray()
        val decoded = TextPreview.decode(whole.copyOf(TextPreview.BYTES), true)
        assertTrue(decoded.note.contains("256 KiB"))
        assertTrue(decoded.pages.all { it.text.length <= TextPreview.PAGE && '\uFFFD' !in it.text })
        val value = "a".repeat(TextPreview.PAGE - 1) + "📄\r\n完成"
        val pages = TextPreview.decode(value.toByteArray(), false).pages
        assertEquals("a".repeat(TextPreview.PAGE - 1), pages.first().text)
        assertEquals("📄\n完成", pages.last().text)
        assertTrue(TextPreview.supports("注释.SRT"))
        assertFalse(TextPreview.supports("电影.ts"))
        for (ext in listOf("doc", "XLS", "pPt", "DOCX", "xlsx", "pptx")) {
            assertTrue(OfficePreview.supports("文件.$ext"))
            assertTrue(canPreviewDocument("文件.$ext"))
            assertFalse(OfficePreview.supports("文件.$ext.part"))
        }
    }

    private fun archive(vararg parts: Pair<String, String>): File {
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, xml) in parts) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(xml.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    @Test fun docxRunsLineBreaksAndTextLimit() {
        val file = archive("word/document.xml" to """<w:document xmlns:w="urn:word"><w:body>
            <w:p><w:r><w:t>手机</w:t><w:tab/><w:t>&amp; 电视</w:t></w:r></w:p>
            <w:p><w:r><w:t>第二段</w:t><w:br/><w:t>尾</w:t></w:r></w:p></w:body></w:document>""")
        assertEquals("手机\t& 电视\n第二段\n尾", OfficePreview.read(file, "示例.DOCX").pages.single().text)
        val large = archive("word/document.xml" to "<p><t>" + "x".repeat(200_000) + "</t></p>")
        val doc = OfficePreview.read(large, "x.docx")
        assertTrue(doc.note.contains("已截断"))
        assertTrue(doc.pages.sumOf { it.text.length } <= 128 * KIB)
        assertThrows(Stopped::class.java) { OfficePreview.read(file, "x.docx") { false } }
    }

    @Test fun sheetsResolveSparseColumnsSharedStringsAndFormulaCache() {
        val file = archive(
            "xl/workbook.xml" to """<workbook xmlns:r="urn:doc/relationships"><sheets>
                <sheet name="清单" r:id="main"/><sheet name="隐藏" state="hidden" r:id="hidden"/>
                </sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships>
                <Relationship Id="main" Target="/xl/worksheets/sheet7.xml"/>
                <Relationship Id="hidden" Target="worksheets/sheet2.xml"/></Relationships>""",
            "xl/sharedStrings.xml" to """<sst><si><r><t>电</t></r><r><t>视</t></r><rPh><t>dian shi</t></rPh></si></sst>""",
            "xl/worksheets/sheet7.xml" to """<worksheet><sheetData>
                <row r="2"><c r="A2" t="s"><v>0</v></c><c r="C2"><f>SUM(1,2)</f><v>3</v></c>
                <c r="D2" t="inlineStr"><is><t>即时</t></is></c></row>
                <row r="4"><c r="B4" t="b"><v>1</v></c></row>
                </sheetData></worksheet>""")
        val page = OfficePreview.read(file, "清单.xlsx").pages.single()
        assertEquals("清单", page.title)
        assertEquals(listOf("#", "A", "B", "C", "D"), page.rows[0])
        assertEquals(listOf("2", "电视", "", "3", "即时"), page.rows[1])
        assertEquals(listOf("4", "", "TRUE"), page.rows[2])
    }

    @Test fun slidesFollowPresentationOrderAndIgnoreExternal() {
        val file = archive(
            "ppt/presentation.xml" to """<p:presentation xmlns:p="urn:p" xmlns:r="urn:doc/relationships">
                <p:sldId id="6" r:id="b"/><p:sldId id="5" r:id="a"/><p:sldId r:id="c"/></p:presentation>""",
            "ppt/_rels/presentation.xml.rels" to """<Relationships>
                <Relationship Id="a" Target="slides/slide2.xml"/>
                <Relationship Id="b" Target="slides/slide10.xml"/>
                <Relationship Id="c" Target="https://invalid.invalid/" TargetMode="External"/></Relationships>""",
            "ppt/slides/slide2.xml" to "<p><t>第二页</t></p>",
            "ppt/slides/slide10.xml" to "<p><t>封面</t></p>")
        val pages = OfficePreview.read(file, "幻灯片.pptx").pages
        assertEquals(listOf("封面", "第二页"), pages.map { it.text })
    }

    @Test fun rejectDeclarationsDamagedAndEncryptedFiles() {
        for (bad in listOf("<!DOCTYPE p [<!ENTITY x '不读取'>]><p><t>&x;</t></p>",
            "<!DOCTYPE p SYSTEM 'file:///unavailable'><p/>", "<p>", "<t>".repeat(100))) {
            val file = archive("word/document.xml" to bad)
            assertThrows(Exception::class.java) { OfficePreview.read(file, "test.docx") }
        }
        assertThrows(LocalFailure::class.java) { OfficePreview.read(folder.newFile(), "test.docx") }
    }
}
