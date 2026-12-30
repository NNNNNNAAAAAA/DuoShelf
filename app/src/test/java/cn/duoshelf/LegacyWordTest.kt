package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LegacyWordTest : LocalizedTest() {
    private fun read(bytes: ByteArray, valid: () -> Boolean = { true }): PreviewDocument {
        val file = File.createTempFile("legacy-word", ".doc")
        try {
            file.writeBytes(bytes)
            return LegacyWord.read(file, valid)
        } finally { file.delete() }
    }

    @Test fun followsCpOrderAndSkipsFieldCodesDeletedRunsAndOtherStories() {
        val result = read(legacyWordFile())
        assertEquals("Intro link\n中文正文📚", result.pages.single().text)
        assertTrue(result.note.contains(msg(R.string.word_text)))
    }

    @Test fun respectsPieceLevelRevisionsAndRejectsLegacyNonPieceFiles() {
        val deleted = read(legacyWordFile { _, t -> t.putShort(55, 0x182) }) // Prm0: sprmCFRMarkDel = 1
        assertEquals("中文正文📚", deleted.pages.single().text)
        val unsupported = assertThrows(IllegalArgumentException::class.java) {
            read(legacyWordFile { w, _ -> w.putShort(0, 0xA5DC.toShort()) })
        }
        assertEquals(msg(R.string.office_other_app), unsupported.message)
    }

    @Test fun rejectsBadReferencesEncryptionAndCancellation() {
        val locked = assertThrows(IllegalArgumentException::class.java) { read(legacyWordFile(0x300)) }
        assertEquals(msg(R.string.office_encrypted), locked.message)
        assertThrows(IllegalArgumentException::class.java) { read(legacyWordFile { w, _ -> w.putInt(418, Int.MAX_VALUE) }) }
        assertThrows(IllegalArgumentException::class.java) { read(legacyWordFile { _, t -> t.putInt(51, 0x3FFFFFFF) }) }
        assertThrows(IllegalArgumentException::class.java) { read(legacyWordFile { _, t -> t.putInt(8, Int.MAX_VALUE) }) }
        assertThrows(IllegalArgumentException::class.java) { read(legacyWordFile { _, t -> t.putInt(41, -1) }) }
        assertThrows(Stopped::class.java) { read(legacyWordFile()) { false } }
    }
}
