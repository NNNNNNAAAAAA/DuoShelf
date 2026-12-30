package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LegacySlidesTest : LocalizedTest() {
    private fun read(bytes: ByteArray, valid: () -> Boolean = { true }): PreviewDocument {
        val file = File.createTempFile("legacy-slides", ".ppt")
        try {
            file.writeBytes(bytes)
            return LegacySlides.read(file, valid)
        } finally { file.delete() }
    }

    @Test fun resolvesLatestPersistObjectsAndOnlyVisibleTextboxReferences() {
        val result = read(legacySlidesFile())
        assertEquals(listOf("第一页", "Slide 2\nCafé"), result.pages.map { it.text })
        assertEquals(listOf(msg(R.string.slide_number, 1), msg(R.string.slide_number, 2)), result.pages.map { it.title })
    }

    @Test fun rejectsEncryptionCyclesAndInvalidTextReferences() {
        val locked = assertThrows(IllegalArgumentException::class.java) { read(legacySlidesFile(encrypted = true)) }
        assertEquals(msg(R.string.office_encrypted), locked.message)
        assertThrows(IllegalArgumentException::class.java) { read(legacySlidesFile(cycle = true)) }
        assertThrows(IllegalArgumentException::class.java) { read(legacySlidesFile(wrongRef = true)) }
        assertThrows(Stopped::class.java) { read(legacySlidesFile()) { false } }
    }
}
