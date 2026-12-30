package cn.duoshelf

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

class IncomingStreamTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    private open class ShortInput(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var reads = 0
        var closes = 0
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            reads++
            return super.read(b, off, minOf(len, 2039))
        }
        override fun close() { closes++; super.close() }
    }

    @Test fun streamsShortReadsOnceAndReleasesEvenEmptySources() {
        for (data in listOf(ByteArray(0), ByteArray(700_013) { (it * 199 + 17).toByte() })) {
            val stream = ShortInput(data)
            val input = IncomingStream(stream, data.size.toLong())
            val out = ByteArrayOutputStream()
            var progress = 0
            val result = input.use {
                val proof = it.digest(data.size.toLong(), Control(), out) { n -> progress += n }
                val reads = stream.reads
                assertEquals(proof.stamp, it.stamp())
                assertEquals(reads, stream.reads)
                proof
            }
            assertEquals(data.size, progress)
            assertArrayEquals(data, out.toByteArray())
            assertEquals(sha256().digest(data).hex(), result.sha)
            input.close()
            assertEquals(1, stream.closes)
            assertThrows(LocalFailure::class.java) { input.stamp() }
        }
    }

    @Test fun rejectsEarlyEofAndAnyExtraByteIncludingAfterZeroLength() {
        for ((actual, declared) in listOf(0 to 1, 1 to 0, 511 to 512, 512 to 511)) {
            val stream = ShortInput(ByteArray(actual))
            val output = ByteArrayOutputStream()
            IncomingStream(stream, declared.toLong()).use { reader ->
                assertEquals(declared.toLong(), reader.stamp().size)
                assertEquals(0, stream.reads)
                assertThrows(LocalFailure::class.java) { reader.digest(declared.toLong(), Control(), output) }
                assertThrows(LocalFailure::class.java) { reader.stamp() }
            }
            assertEquals(minOf(actual, declared), output.size())
            assertEquals(1, stream.closes)
        }
    }

    @Test fun boundsEveryReadAndDoesNotSeek() {
        IncomingStream(byteArrayOf(9, 8, 7).inputStream(), 3L).use { input ->
            val bytes = ByteArray(6)
            assertEquals(512 * KIB, input.maxRead)
            assertThrows(IllegalArgumentException::class.java) { input.read(1L, bytes, 0, 1) }
            assertThrows(IllegalArgumentException::class.java) { input.read(0L, bytes, -1, 1) }
            assertThrows(IllegalArgumentException::class.java) { input.read(0L, bytes, Int.MAX_VALUE, 2) }
            assertThrows(IllegalArgumentException::class.java) { input.read(0L, bytes, 0, 4) }
            assertEquals(3, input.read(0L, bytes, 2, 3))
            assertArrayEquals(byteArrayOf(0, 0, 9, 8, 7, 0), bytes)
            assertThrows(IllegalArgumentException::class.java) { input.read(0L, bytes, 0, 1) }
        }
    }

    @Test fun offsetsCrossFourGiBWithoutAllocatingTheFile() {
        val size = 4L * 1024 * MIB + 17
        var remaining = size
        val virtual = object : InputStream() {
            override fun read(): Int = error("Expected a bulk read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining == 0L) return -1
                val n = minOf(len.toLong(), remaining).toInt()
                remaining -= n
                return n
            }
        }
        IncomingStream(virtual, size).use { reader ->
            val buffer = ByteArray(reader.maxRead + 1)
            assertThrows(IllegalArgumentException::class.java) { reader.read(0L, buffer, 0, buffer.size) }
            val stamp = reader.stamp()
            assertEquals(size, stamp.size)
            var cursor = 0L
            while (cursor < size) {
                val count = minOf(reader.maxRead.toLong(), size - cursor).toInt()
                cursor += reader.read(cursor, buffer, 0, count)
            }
            assertEquals(size, cursor)
            assertEquals(stamp, reader.stamp())
        }
    }

    @Test fun cacheAllowsExactLimitsAndLeavesInputOwnershipWithCaller() {
        for (max in listOf(0L, 300_003L, Long.MAX_VALUE)) {
            val data = ByteArray(minOf(max, 300_003L).toInt()) { it.toByte() }
            val source = ShortInput(data)
            val file = cacheIncoming(source, folder.root, Control(), max)
            assertEquals(folder.root.canonicalFile, requireNotNull(file.parentFile).canonicalFile)
            assertArrayEquals(data, file.readBytes())
            assertEquals(0, source.closes)
            assertTrue(file.delete())
        }
    }

    @Test fun cacheCleansOnlyItsTemporaryFileOnOverflowCancellationOrReadError() {
        val existing = folder.newFile("keep")
        for (limit in listOf(0L, 2500L)) {
            val source = ShortInput(ByteArray(5000))
            assertThrows(LocalFailure::class.java) { cacheIncoming(source, folder.root, Control(), limit) }
            assertEquals(5000L - limit - 1, source.available().toLong())
            assertEquals(0, source.closes)
        }
        val control = Control()
        val cancelled = object : ShortInput(ByteArray(5000)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (reads == 1) control.stop(Stop.CANCEL)
                return super.read(b, off, len)
            }
        }
        assertThrows(Stopped::class.java) { cacheIncoming(cancelled, folder.root, control, 5000) }
        assertEquals(0, cancelled.closes)
        assertThrows(Stopped::class.java) { cacheIncoming(cancelled, folder.root, control, 5000) }
        assertEquals(2, cancelled.reads)
        for (badRead in listOf(0, -2, 5001, null)) {
            val invalid = object : ShortInput(ByteArray(5000)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (reads == 0) return super.read(b, off, len)
                    return badRead ?: throw IOException("provider")
                }
            }
            assertThrows(LocalFailure::class.java) { cacheIncoming(invalid, folder.root, Control(), 5000) }
            assertEquals(0, invalid.closes)
            IncomingStream(invalid, 5000).use { reader ->
                assertThrows(LocalFailure::class.java) { reader.digest(5000, Control()) }
            }
            assertEquals(1, invalid.closes)
        }
        assertEquals(listOf(existing), folder.root.listFiles()!!.toList())
    }
}
