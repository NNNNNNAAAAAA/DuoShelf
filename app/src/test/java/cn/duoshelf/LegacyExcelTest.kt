package cn.duoshelf

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LegacyExcelTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    private fun file(data: ByteArray) = folder.newFile().apply { writeBytes(data) }
    private fun read(data: ByteArray) = LegacyExcel.read(file(legacyContainer("Workbook" to data))) { true }

    @Test fun unicodeContinuationRichRunsFormulaCacheAndSparseRows() {
        val first = legacySheet {
            record(0xfd) { cell(2, 0); int(0) }
            record(0xfd) { cell(2, 2); int(1) }
            record(0xbd) { // Three compact RK values
                short(3); short(0)
                short(0); int((-13 shl 2) or 2)
                short(0); int((2345 shl 2) or 3)
                short(0); int((1.5.toBits() ushr 32).toInt())
                short(2)
            }
            formula(4, 0, 0)
            record(0x207) { unicode("计算结果") }
            formula(4, 1, 1, 1)
            formula(4, 2, 2, 7)
            record(6) { cell(4, 3); double(9.25); write(ByteArray(8)) }
            record(0x205) { cell(4, 4); short(0) }
        }
        val other = legacySheet { record(0x204) { cell(0, 1); unicode("数据") } }
        val pages = read(legacyWorkbook("采购" to first, "hidden" to other, "分店" to other) {
            record(0xfc) { int(2); int(2); short(3); write(8); short(1); write(65) }
            record(0x3c) { write(1); write("中文".toByteArray(Charsets.UTF_16LE)); short(0) }
            record(0x3c) { short(0); unicode("第二格") }
        }).pages
        assertEquals(listOf("采购", "分店"), pages.map { it.title })
        val rows = pages[0].rows
        assertEquals(listOf("#", "A", "B", "C", "D", "E"), rows[0])
        assertEquals(listOf("3", "A中文", "", "第二格"), rows[1])
        assertEquals(listOf("4", "-13", "23.45", "1.5"), rows[2])
        assertEquals(listOf("5", "计算结果", "TRUE", "#DIV/0!", "9.25", "FALSE"), rows[3])
        assertEquals("#\tA\tB\n1\t\t数据", pages[1].text)
    }

    @Test fun customTimeAndBothDateSystems() {
        fun dates(system: Int): List<String> {
            val sheet = legacySheet {
                record(0x27e) { cell(0, 0, 0); int(60 * 4 + 2) }
                record(0x203) { cell(0, 1, 1); double(61.5) }
                record(0x203) { cell(0, 2, 2); double(1.25) }
                record(0x203) { cell(0, 3, 3); double(46044.0) }
            }
            return read(legacyWorkbook("日期" to sheet) {
                record(0x22) { short(system) }
                for (id in listOf(14, 22, 46, 165)) record(0xe0) { short(0); short(id); write(ByteArray(16)) }
                record(0x41e) { short(165); unicode("yyyy-mm-dd") }
            }).pages.single().rows[1]
        }
        assertEquals(listOf("1", "1900-02-29", "1900-03-01 12:00:00", "30:00:00", "2026-01-22"), dates(0))
        assertEquals("1904-03-01", dates(1)[1])
    }

    @Test fun hiddenRowsAndColumnsLimitsPaginationAndNoSurrogateSplit() {
        val body = legacySheet {
            record(0x208) { short(0); write(ByteArray(10)); int(0x20) }
            record(0x7d) { short(1); short(1); int(0); int(1) }
            record(0x204) { cell(0, 0); unicode("hidden row") }
            record(0x204) { cell(1, 1); unicode("hidden column") }
            record(0x204) { cell(1, 2); unicode("a".repeat(510) + "📄尾") }
            record(0x204) { cell(1, 20); unicode("too far") }
            repeat(320) { i -> record(0x203) { cell(i + 2, 0); double(i.toDouble()) } }
        }
        val doc = read(legacyWorkbook("test" to body))
        assertTrue(doc.note.contains(msg(R.string.truncated)))
        assertEquals(17, doc.pages.size)
        assertEquals(300, doc.pages.sumOf { it.rows.size - 1 })
        assertEquals(listOf("2", "", "", "a".repeat(510) + "…"), doc.pages[0].rows[1])
        assertEquals("301", doc.pages.last().rows.last()[0])
        assertTrue(doc.pages.none { "hidden" in it.text || "too far" in it.text })
    }

    @Test fun encryptedContainerFilePassBrokenStringAndCancellation() {
        val empty = legacySheet {}
        val encrypted = legacyContainer("Workbook" to legacyWorkbook("test" to empty), "EncryptionInfo" to byteArrayOf())
        val e = assertThrows(IllegalArgumentException::class.java) { LegacyCompound(file(encrypted)) { true } }
        assertEquals(msg(R.string.office_encrypted), e.message)
        val protected = legacyWorkbook("test" to empty) { record(0x2f) { short(1) } }
        val f = assertThrows(LocalFailure::class.java) { read(protected) }
        assertEquals(msg(R.string.office_encrypted), f.message)
        val broken = legacyWorkbook("test" to empty) { record(0xfc) { int(1); int(1); short(5); write(1); short(72) } }
        assertThrows(IllegalArgumentException::class.java) { read(broken) }
        val input = file(legacyContainer("Workbook" to protected))
        assertThrows(Stopped::class.java) { LegacyExcel.read(input) { false } }
    }

    @Test fun largeSectorsAndAllocationTableNeverUsedAsPayload() {
        val content = legacyWorkbook("版本四" to legacySheet { record(0x204) { cell(0, 0); unicode("正常") } })
        val template = legacyContainer("Workbook" to content)
        val raw = ByteArray(4096 * 4)
        template.copyInto(raw, 0, 0, 512)
        val d = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        d.putShort(26, 4).putShort(30, 12).putInt(40, 1)
        for (p in 4096 until 8192 step 4) d.putInt(p, -1)
        d.putInt(4096, -3).putInt(4100, -2).putInt(4104, -2)
        template.copyInto(raw, 8192, 1024, 1536)
        content.copyInto(raw, 12288)
        assertTrue("正常" in LegacyExcel.read(file(raw)) { true }.pages.single().text)

        // Legacy writers may identify their own FAT sector as end-of-chain.
        d.putInt(4096, -2)
        LegacyCompound(file(raw)) { true }.use { assertTrue(it.has("Workbook")) }
        d.putInt(8192 + 128 + 116, 0)
        assertThrows(IllegalArgumentException::class.java) {
            LegacyCompound(file(raw)) { true }.use { it.stream("Workbook", 4096) }
        }
    }

    @Test fun miniStreamAndInvalidChains() {
        val data = legacyWorkbook("检查" to legacySheet { record(0x204) { cell(0, 0); unicode("小表") } })
        val raw = legacyContainer("Workbook" to ByteArray(0))
        val d = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val count = (data.size + 63) / 64
        // FAT sector 2 holds the mini FAT. The root mini-stream begins at sector 3.
        d.putInt(60, 2).putInt(64, 1).putInt(512 + 2 * 4, -2)
        d.putInt(1024 + 116, 3).putLong(1024 + 120, 7L * 512)
        d.putInt(1152 + 116, 0).putLong(1152 + 120, data.size.toLong())
        for (i in 0 until count) d.putInt(1536 + i * 4, if (i == count - 1) -2 else i + 1)
        data.copyInto(raw, 2048)
        val source = file(raw)
        assertTrue("小表" in LegacyExcel.read(source) { true }.pages.single().text)
        LegacyCompound(source) { true }.use {
            assertNull(it.stream("missing", 10))
            assertThrows(IllegalArgumentException::class.java) { it.stream("Workbook", 1) }
            assertArrayEquals(data, it.stream("WORKBOOK", data.size))
            assertArrayEquals(data, it.stream("Workbook", data.size))
        }
        // Self-loop in the mini FAT, then a cyclic directory and an invalid regular FAT link.
        d.putInt(1536, 0)
        assertThrows(IllegalArgumentException::class.java) { LegacyExcel.read(file(raw)) { true } }
        d.putInt(1152 + 72, 1)
        assertThrows(IllegalArgumentException::class.java) { LegacyCompound(file(raw)) { true } }
        val normal = legacyContainer("Workbook" to data)
        ByteBuffer.wrap(normal).order(ByteOrder.LITTLE_ENDIAN).putInt(512 + 2 * 4, 999)
        assertThrows(IllegalArgumentException::class.java) { LegacyExcel.read(file(normal)) { true } }
    }
}
