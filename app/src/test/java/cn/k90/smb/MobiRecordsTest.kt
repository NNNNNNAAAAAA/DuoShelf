package cn.k90.smb

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class MobiRecordsTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun int(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
    private fun ByteArray.field(at: Int, value: Int) = apply { ByteBuffer.wrap(this).putInt(at, value) }

    private fun header(
        length: Int, count: Int = 1, method: Int = 1, version: Int = 6, encoding: Int = 65001,
        extra: Int = 0, metadata: List<Pair<Int, ByteArray>> = emptyList()
    ): ByteArray {
        val fields = metadata.fold(ByteArray(0)) { all, (id, data) -> all + int(id) + int(data.size + 8) + data }
        val exth = "EXTH".toByteArray() + int(12 + fields.size) + int(metadata.size) + fields
        val title = "Book".toByteArray()
        return ByteBuffer.allocate(280 + exth.size + title.size).apply {
            putShort(0, method.toShort())
            putInt(4, length)
            putShort(8, count.toShort())
            putShort(10, 4096)
            position(16)
            put("MOBI".toByteArray())
            putInt(20, 264)
            putInt(28, encoding)
            putInt(36, version)
            putInt(84, 280 + exth.size)
            putInt(88, title.size)
            putInt(128, 64)
            putShort(242, extra.toShort())
            position(280)
            put(exth)
            put(title)
        }.array()
    }

    private fun database(vararg records: ByteArray): File {
        val out = ByteBuffer.allocate(80 + 8 * records.size + records.sumOf { it.size })
        out.position(60)
        out.put("BOOKMOBI".toByteArray())
        out.putShort(76, records.size.toShort())
        out.position(80 + 8 * records.size)
        records.forEachIndexed { index, data ->
            out.putInt(78 + 8 * index, out.position())
            out.put(data)
        }
        return folder.newFile().also { it.writeBytes(out.array()) }
    }

    private fun File.book() = MobiRecords(this).use { it.read { true } }
    private fun File.failure() = assertThrows(LocalFailure::class.java) { book() }.message

    @Test fun palmOverlapsAreRemovedBeforeDecodingSplitUtf8() {
        val text = "aaaaaa C中"
        val first = bytes(97, 0x80, 0x0a, 0xc3, 1, 0xe4, 0xb8, 0xad, 2, 55, 0x82, 88, 0x82)
        val second = bytes(2, 0xb8, 0xad, 0) + ByteArray(128) + bytes(0x81, 2, 0x81)
        val h = header(text.toByteArray().size, 2, 2, extra = 7)
        val book = database(h, first, second).book()
        assertEquals(text, String(book.bytes, book.charset))
        assertEquals("Book", book.title)
        assertEquals(-1, book.tocIndex)
        assertEquals(-1, book.firstImage)
        val legacy = database(header(3, encoding = 1252), bytes(0x80, 32, 0xe9)).book()
        assertEquals("€ é", String(legacy.bytes, legacy.charset))
    }

    @Test fun standalonePaddingIsCheckedBeforeReadingOverlapOrCompressedData() {
        for (pad in 1..3) {
            val text = ByteArray(7 - pad) { 65 }
            val raw = text + bytes(0) // Empty UTF-8 overlap for the text record only.
            val h = header(text.size, 2, version = 7, extra = 1).field(108, 3)
            val decoded = database(h, raw, ByteArray(pad), bytes(1)).book()
            assertArrayEquals(text, decoded.bytes)
            assertEquals(3, decoded.firstImage)
        }
        // The size for alignment is the stored length, not the decompressed byte count.
        val palm = header(2, 2, method = 2)
        assertArrayEquals(bytes(32, 65), database(palm, bytes(0xc1), ByteArray(3)).book().bytes)
    }

    @Test fun hybridPaddingIsRelativeToTheChosenEditionsFirstTextRecord() {
        val old = header(2, 2, version = 7, extra = 1, metadata = listOf(121 to int(5))).field(108, 3)
        val modern = header(3, 2, version = 8, extra = 1).field(192, 3).field(196, 2)
        val body = "文".toByteArray()
        val text = body + bytes(65, 66, 0)
        val table = "FDST".toByteArray() + int(12) + int(2) + int(0) + int(3) + int(3) + int(5)
        val mixed = database(old, bytes(65, 66, 0), bytes(0), bytes(1, 2, 3), "BOUNDARY".toByteArray(),
            modern, text, bytes(0, 0), table).book()
        assertEquals(8, mixed.version)
        assertEquals(3, mixed.firstImage)
        assertArrayEquals(body, mixed.bytes)
    }

    @Test fun paddingCannotMaskBadRecordsOrIncompleteFlows() {
        val h = header(2, 2, extra = 1)
        val text = bytes(65, 66, 0)
        for (trailer in listOf(bytes(), bytes(1), bytes(0, 0), ByteArray(5))) {
            assertEquals(msg(R.string.mobi_invalid), database(h, text, trailer).failure())
        }
        database(header(1, 2), bytes(65), bytes(0, 1, 0)).failure()
        database(header(2, 3, extra = 1), text, bytes(0), bytes(0)).failure()
        database(header(2, 3, extra = 1), bytes(65, 0), bytes(0), bytes(66, 0)).failure()
        database(header(3, 2, extra = 1), text, bytes(0)).failure()
        val modern = header(2, 2, version = 8, extra = 1).field(192, 3).field(196, 2)
        val fdst = "FDST".toByteArray() + int(12) + int(2) + int(0) + int(2) + int(2) + int(4)
        database(modern, text, bytes(0), fdst).failure()
    }

    @Test fun hybridSelectsNewTextWithSharedImagesAndRelativeIndexes() {
        val legacy = header(1, metadata = listOf(100 to "作者".toByteArray(), 121 to int(4))).field(108, 2)
        val body = "<html>新版</html>".toByteArray()
        val css = "p { color: red }".toByteArray()
        val image = """<svg><image xlink:href="kindle:embed:0001?mime=image/jpeg"/></svg>""".toByteArray()
        val remote = """<svg><image href="https://invalid.example/1.png"/></svg>""".toByteArray()
        val text = body + css + image + remote
        val table = "FDST".toByteArray() + int(12) + int(4) + int(0) + int(body.size) +
            int(body.size) + int(body.size + css.size) + int(body.size + css.size) + int(text.size - remote.size) +
            int(text.size - remote.size) + int(text.size)
        val kf8 = header(text.size, 2, version = 8, metadata = listOf(503 to "书名".toByteArray()))
            .field(192, 3).field(196, 4).field(244, 4).field(248, 5).field(252, 6)
        val split = body.size + css.size + 3
        for (length in listOf(text.size, body.size)) {
            val file = database(legacy, bytes(65), bytes(1), "BOUNDARY".toByteArray(),
                kf8.copyOf().field(4, length), text.copyOf(split), text.copyOfRange(split, text.size),
                table, bytes(1), bytes(2), bytes(3))
            val book = file.book()
            assertArrayEquals(body, book.bytes)
            assertEquals(mapOf(2 to 2), book.flowImages)
            assertEquals(listOf(8, 2, 8, 9, 10), listOf(book.version, book.firstImage,
                book.tocIndex, book.fragmentIndex, book.skeletonIndex))
            assertEquals("书名", book.title)
            assertEquals("作者", book.author)
        }
    }

    private fun huffTable() = ByteBuffer.allocate(1304).apply {
        put("HUFF".toByteArray())
        putInt(24)
        putInt(24)
        putInt(1048)
        position(24)
        repeat(256) { putInt(0xff88) } // Eight-bit code. FF denotes entry 0, FE denotes entry 1, etc.
    }.array()

    private fun dictionary(first: ByteArray, second: ByteArray, literal: Boolean) =
        ByteBuffer.allocate(24 + first.size + second.size).apply {
            put("CDIC".toByteArray())
            putInt(16)
            putInt(4)
            putInt(1)
            putShort(4)
            putShort((6 + first.size).toShort())
            val flag = if (literal) 0x8000 else 0
            putShort((flag or first.size).toShort())
            put(first)
            putShort((flag or second.size).toShort())
            put(second)
        }.array()

    @Test fun huffResolvesPhrasesAndRejectsCyclesAndMissingSymbols() {
        val h = header(6, method = 17480).field(112, 2).field(116, 3)
        val table = huffTable()
        val literal = dictionary(bytes(88), bytes(89), true)
        val phrase = dictionary(bytes(255, 254), bytes(254, 255), false)
        val payload = bytes(253, 252, 253)
        val book = database(h, payload, table, literal, phrase).book()
        assertEquals("XYYXXY", String(book.bytes, book.charset))
        database(h, payload, table, literal, dictionary(bytes(252), bytes(253), false)).failure()
        database(h, bytes(245), table, literal, phrase).failure()
        database(h, payload, table.copyOf(200), literal, phrase).failure()
        database(h, payload, table, literal, phrase.copyOf().field(8, Int.MAX_VALUE)).failure()
        // The slow HUFF path consumes nine bits, then ignores the incomplete final code.
        table.field(24 + 255 * 4, 9).field(1048 + 8 * 8, 511).field(1048 + 8 * 8 + 4, 511)
        val slow = database(h.field(4, 1), bytes(255, 128), table, literal, phrase).book()
        assertArrayEquals(bytes(88), slow.bytes)
    }

    @Test fun kf8HuffHeaderMayCountOnlyMarkupWhileTextRecordsIncludeExtraFlows() {
        val body = "<html><body>正文</body></html>".toByteArray()
        val css = "p { color: red }".toByteArray()
        val svg = """<svg><image href="kindle:embed:0001"/></svg>""".toByteArray()
        val afterCss = body.size + css.size
        val total = afterCss + svg.size
        val table = "FDST".toByteArray() + int(12) + int(3) + int(0) + int(body.size) +
            int(body.size) + int(afterCss) + int(afterCss) + int(total)
        for (length in listOf(body.size, total)) {
            val h = header(length, 2, method = 17480, version = 8).field(112, 3).field(116, 3)
                .field(192, 6).field(196, 3).field(108, 7)
            val book = database(h, bytes(255, 254), bytes(253), huffTable(),
                dictionary(body, css, true), dictionary(svg, bytes(65), true), table, bytes(1)).book()
            assertArrayEquals(body, book.bytes)
            assertEquals(mapOf(2 to 7), book.flowImages)
        }
    }

    @Test fun kf8PrimaryLengthStillRequiresContiguousBoundedAndCompleteFlows() {
        val h = header(2, version = 8).field(192, 2).field(196, 2)
        val data = bytes(65, 66, 67, 68)
        val table = "FDST".toByteArray() + int(12) + int(2) + int(0) + int(2) + int(2) + int(4)
        assertArrayEquals(bytes(65, 66), database(h, data, table).book().bytes)
        database(h, data.copyOf(3), table).failure()
        database(h, data.copyOf(5), table).failure()
        database(h.copyOf().field(4, 3), data, table).failure()
        database(h, data, table.copyOf().field(20, 1)).failure()
        database(h, data, table.copyOf().field(20, 3)).failure()
        database(h, data, table.copyOf().field(24, 1)).failure()
        database(h, data, table.copyOf().field(24, 64 * KIB + 1)).failure()
        assertEquals(msg(R.string.document_too_large),
            database(h, data, table.copyOf().field(24, 16 * MIB + 1)).failure())
    }

    @Test fun encryptedEditionsAreRefusedBeforeDecoding() {
        val message = msg(R.string.ebook_encrypted)
        assertEquals(message, database(header(1).field(12, 1 shl 16), bytes(65)).failure())
        for (field in listOf(168, 172, 176))
            assertEquals(message, database(header(1).field(field, 1), bytes(65)).failure())
        val old = header(1, metadata = listOf(121 to int(3)))
        val newer = header(1, version = 8).field(12, 2 shl 16)
        assertEquals(message, database(old, bytes(65), "BOUNDARY".toByteArray(), newer, bytes(66)).failure())
    }

    @Test fun malformedRangesAndOversizedDataFailWithoutPartialText() {
        assertEquals(msg(R.string.document_too_large), database(header(16 * MIB + 1), bytes(1)).failure())
        assertEquals(msg(R.string.mobi_unsupported), database(header(1, method = 9), bytes(1)).failure())
        val h = header(1, method = 2)
        for (invalid in listOf(bytes(128, 0), bytes(128, 8), bytes(128), bytes(3, 80), bytes(0xc3)))
            database(h, invalid).failure()
        database(header(2, extra = 2), bytes(1, 2, 0xff)).failure()
        database(header(2, extra = 1), bytes(1, 2, 3)).failure()
        database(header(2, extra = 2), bytes(1, 2, 3, 4, 5)).failure()
        database(header(1, version = 8).field(192, 2).field(196, 2), bytes(1),
            "FDST".toByteArray() + int(12) + int(2) + int(0) + int(2) + int(2) + int(3)).failure()
        database(header(2), bytes(1)).failure()
        database(header(16 * MIB), bytes(1)).failure()
        database(header(1, count = 2), bytes(1)).failure()
        database(header(1).field(284, Int.MAX_VALUE), bytes(1)).failure()
        database(header(1), bytes(1)).apply { writeBytes(readBytes().field(86, 1)) }.failure()
        database(header(1), bytes(1)).apply { writeBytes(readBytes().copyOf(75)) }.failure()
    }

    @Test fun cancelledReadAndConcurrentIllustrations() {
        val parts = Array(8) { i -> ByteArray(4096) { i.toByte() } }
        val file = database(header(1), bytes(1), *parts)
        MobiRecords(file).use { book ->
            assertThrows(Stopped::class.java) { book.read { false } }
            var calls = 0
            assertThrows(Stopped::class.java) { book.read { ++calls == 1 } }
            assertThrows(LocalFailure::class.java) { book.record(2, 4095) }
            assertThrows(LocalFailure::class.java) { book.record(-1, 4096) }
            assertThrows(LocalFailure::class.java) { book.record(10, 4096) }
            val executor = Executors.newFixedThreadPool(3)
            try {
                val jobs = List(48) { i -> Callable {
                    val part = i % parts.size
                    book.record(2 + part, 4096).contentEquals(parts[part])
                } }
                assertTrue(executor.invokeAll(jobs).all { it.get() })
            } finally { executor.shutdownNow() }
        }
        assertTrue(file.delete())
    }
}