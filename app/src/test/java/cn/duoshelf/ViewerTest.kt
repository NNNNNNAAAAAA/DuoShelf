package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test

class ViewerTest : LocalizedTest() {
    @Test fun directImageTypesIgnoreCase() {
        for (name in listOf("RAW.final.JPEG", "相册.JFIF", "A.HeIF", "cover.WEBP", "全景照.avif")) {
            assertTrue(isPicture(name))
            assertTrue(mediaType(name).startsWith("image/"))
        }
        assertFalse(isPicture("x.jpg.docx"))
        assertFalse(isPicture("no_extension"))
    }

    @Test fun musicVideoAndOfficeTypesDoNotDependOnTvMimeTables() {
        for (ext in Category.AUDIO.extensions) assertTrue(mediaType("test.$ext").startsWith("audio/"))
        for (ext in Category.VIDEO.extensions) assertTrue(mediaType("test.$ext").startsWith("video/"))
        assertEquals("application/pdf", mediaType("节目单.PDF"))
        assertTrue(mediaType("图表.xlsx").endsWith("spreadsheetml.sheet"))
        assertTrue(mediaType("文稿.docx").endsWith("wordprocessingml.document"))
        assertTrue(mediaType("课件.pptx").endsWith("presentationml.presentation"))
        assertEquals("video/mp2t", mediaType("01.M2TS"))
        assertEquals("audio/*", alternativeType(mediaType("无损.FLAC")))
        assertEquals("video/*", alternativeType(mediaType("01.MKV")))
        assertEquals("*/*", alternativeType(mediaType("讲义.pdf")))
    }

    @Test fun sampleLimitsDecodedAreaAndPanoramaEdges() {
        assertEquals(1, previewSample(1600, 960, 128L * MIB))
        assertEquals(2, previewSample(4000, 3000, 128L * MIB))
        for (heap in listOf(48L, 96L, 128L, 512L)) for ((w,h) in listOf(
            1920 to 1080, 12000 to 9000, 80000 to 10, 31 to Int.MAX_VALUE)) {
            val sample = previewSample(w, h, heap * MIB)
            val a = (w.toLong() + sample - 1) / sample
            val b = (h.toLong() + sample - 1) / sample
            assertTrue(maxOf(a,b) <= 8192L)
            assertTrue(a * b <= minOf(6L * MIB, heap * MIB / 32))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidBoundsAreNotDecoded() {
        previewSample(-1, -1, 128L * MIB)
    }
}
