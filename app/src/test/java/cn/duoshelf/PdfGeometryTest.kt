package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test

class PdfGeometryTest : LocalizedTest() {
    @Test fun documentActionsAreCaseInsensitiveAndAvoidFalseMatches() {
        for ((file, text) in listOf("图册.PDf" to "预览 PDF", "书.ePUB" to "阅读 EPUB",
            "信件.DOCX" to "预览文档", "日志.TXT" to "预览文本")) {
            assertTrue(canPreviewDocument(file))
            assertEquals(text, openLabel(file))
        }
        assertEquals("application/epub+zip", mediaType("图册.EPUB"))
        assertFalse(canPreviewDocument("图册.pdf.zip"))
        assertFalse(canPreviewDocument("ebook.epub.part"))
        assertFalse(canPreviewDocument("epub"))
    }

    @Test fun portraitAndLandscapeFitWithoutCropping() {
        assertEquals(600 to 900, PdfSlice().dimensions(200, 300, 600, 1500, 1000000))
        assertEquals(600 to 400, PdfSlice().dimensions(300, 200, 600, 1500, 1000000))
        assertEquals(400 to 400, PdfSlice(.25f, 0f, .75f, 1f).dimensions(200, 100, 400, 900, 1000000))
    }

    @Test fun zoomMapsTheVisiblePartToTheOriginalPage() {
        assertNull(PdfSlice.visible(10f, 5f, 90f, 80f, 120, 120))
        assertNull(PdfSlice.visible(150f, 50f, 100f, 100f, 100, 100))
        assertNull(PdfSlice.visible(Float.NaN, 0f, 100f, 100f, 50, 50))
        assertEquals(PdfSlice(.25f,.25f,.75f,.75f), PdfSlice.visible(-50f,-100f,200f,400f,100,200))
        assertEquals(PdfSlice(0f,.5f,1f,1f), PdfSlice.visible(10f,-200f,80f,400f,100,200))
    }

    @Test fun veryLargeOrNarrowPagesRespectBothLimits() {
        for (limit in listOf(1, 20000, PdfSlice.budget(64L * MIB), PdfSlice.MAX_PIXELS, Int.MAX_VALUE)) {
            for ((w,h) in listOf(1 to Int.MAX_VALUE, Int.MAX_VALUE to 5, 6000 to 9000, 8 to 5)) {
                val (a,b) = PdfSlice().dimensions(w,h,Int.MAX_VALUE,Int.MAX_VALUE,limit)
                assertTrue(a in 1..PdfSlice.EDGE && b in 1..PdfSlice.EDGE)
                assertTrue(a.toLong()*b <= minOf(limit, PdfSlice.MAX_PIXELS))
            }
        }
        assertThrows(IllegalArgumentException::class.java) { PdfSlice(0f,0f,Float.NaN,1f) }
        assertThrows(IllegalArgumentException::class.java) { PdfSlice().dimensions(0,200,100,100,1000) }
    }
}
