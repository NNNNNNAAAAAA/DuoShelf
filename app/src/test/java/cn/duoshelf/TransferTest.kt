package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

private val remote = Remote(Server("127.0.0.1", 1445), "demo", "目录\\大文件.bin")
private val plan = Plan(4, 512 * KIB)

private open class TestReader(val data: ByteArray, override val maxRead: Int = 1024 * KIB) : Reader {
    var version = Stamp(data.size.toLong(), 12, 14, 11, 42, "fixture")
    override fun stamp() = version
    override fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int {
        require(length <= maxRead)
        data.copyInto(buffer, start, at.toInt(), at.toInt() + length)
        return length
    }
    override fun close() {}
}

private open class Memory(size: Int) : Destination {
    val bytes = ByteArray(size)
    var synced = false
    override val length get() = bytes.size.toLong()
    override fun write(at: Long, data: ByteArray, size: Int) {
        data.copyInto(bytes, at.toInt(), 0, size)
    }
    override fun read(at: Long, data: ByteArray, size: Int): Int {
        bytes.copyInto(data, 0, at.toInt(), at.toInt() + size)
        return size
    }
    override fun sync() { synced = true }
    override fun close() {}
}

private fun Reader.record(setting: Plan = plan) =
    Record(remote, stamp(), fingerprint(stamp().size, Control()), "fixture", "work.part", setting, "")

private fun Record.encode() = ByteArrayOutputStream().also { Checkpoint.encode(this, it) }.toByteArray()
private fun ByteArray.restore() = Checkpoint.decode(ByteArrayInputStream(this))

class TransferTest : LocalizedTest() {
    @Test fun outOfOrderAndOddTail() {
        val input = Random(6).nextBytes(PART * 3 + 107)
        val ready = CountDownLatch(1)
        val output = object : Memory(input.size) {
            override fun write(at: Long, data: ByteArray, size: Int) {
                if (at == 0L) check(ready.await(5, TimeUnit.SECONDS))
                super.write(at, data, size)
                if (at >= PART) ready.countDown()
            }
        }
        val reader = TestReader(input)
        val rec = reader.record()
        val engine = TransferEngine(rec, output, Control()) { assertTrue(output.synced) }
        engine.transfer(listOf(reader))
        assertEquals(input.size.toLong(), rec.completed())
        assertArrayEquals(input, output.bytes)
        assertEquals(sha256().digest(input).hex(), engine.verify(true))
    }

    @Test fun emptySmallAndExactBoundaries() {
        for (size in listOf(0, 1, 65535, 65536, 65537, PART - 1, PART, PART + 1)) {
            val reader = TestReader(Random(1).nextBytes(size))
            val output = Memory(size)
            val state = reader.record()
            val engine = TransferEngine(state, output, Control()) {}
            engine.transfer(listOf(reader))
            assertEquals(size.toLong(), state.completed())
            assertEquals(sha256().digest(reader.data).hex(), engine.verify(true))
        }
    }

    @Test fun shortReadsAndNegotiatedCeiling() {
        val source = object : TestReader(Random(2).nextBytes(PART + 3), 65536) {
            override fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int {
                assertTrue(length <= maxRead)
                return super.read(at, buffer, start, minOf(7843, length))
            }
        }
        val out = Memory(source.data.size)
        TransferEngine(source.record(), out, Control()) {}.transfer(listOf(source))
        assertArrayEquals(source.data, out.bytes)
    }

    @Test fun interruptedPartNeverTrustedResumeWithDifferentPlan() {
        val reader = TestReader(Random(7).nextBytes(3 * PART + 90))
        val out = Memory(reader.data.size)
        val rec = reader.record(Plan(1, 64 * KIB))
        val control = Control()
        lateinit var persisted: ByteArray
        var position = 0
        assertThrows(Stopped::class.java) {
            TransferEngine(rec, out, control) { persisted = it.encode() }.transfer(listOf(reader)) {
                position += it
                if (position > PART + 128 * KIB) control.stop(Stop.PAUSE)
            }
        }
        val resumed = persisted.restore().copy(plan = Plan(8, MIB))
        assertEquals(PART.toLong(), resumed.completed())
        assertEquals(rec.remote, resumed.remote)
        assertEquals(rec.stamp, resumed.stamp)
        val engine = TransferEngine(resumed, out, Control()) {}
        engine.verify(false)
        val written = AtomicLong()
        engine.transfer(listOf(reader)) { written.addAndGet(it.toLong()) }
        assertEquals(reader.data.size.toLong() - PART, written.get())
        assertArrayEquals(reader.data, out.bytes)
        assertEquals(sha256().digest(reader.data).hex(), engine.verify(true))
    }

    @Test fun diskCorruptionOnlyRedownloadsDamagedPart() {
        val reader = TestReader(Random(8).nextBytes(PART + 142))
        val rec = reader.record()
        val out = Memory(reader.data.size)
        val engine = TransferEngine(rec, out, Control()) {}
        engine.transfer(listOf(reader))
        out.bytes[PART + 5]++
        assertThrows(LocalFailure::class.java) { engine.verify(true) }
        assertEquals(PART.toLong(), rec.completed())
        val rewritten = AtomicLong()
        engine.transfer(listOf(reader)) { rewritten.addAndGet(it.toLong()) }
        assertEquals(142L, rewritten.get())
        assertEquals(sha256().digest(reader.data).hex(), engine.verify(true))
    }

    @Test fun changesAtSameLengthBlockResumeAndWrongHashBlocksPublication() {
        val reader = TestReader(Random(4).nextBytes(MIB))
        val output = Memory(reader.data.size)
        val rec = reader.record()
        val engine = TransferEngine(rec, output, Control()) {}
        reader.version = rec.stamp.copy(changed = 23)
        assertThrows(SourceChanged::class.java) { engine.transfer(listOf(reader)) }
        reader.version = rec.stamp
        reader.data[MIB / 2]++
        assertThrows(SourceChanged::class.java) { engine.transfer(listOf(reader)) }
        assertEquals(0, rec.completed())
        val wrong = reader.record().copy(expected = "0".repeat(64))
        val badHash = TransferEngine(wrong, output, Control()) {}
        badHash.transfer(listOf(reader))
        assertThrows(LocalFailure::class.java) { badHash.verify(true) }
    }

    @Test fun sourceChangeWhileReadingIsCaughtBeforePublish() {
        val reader = TestReader(Random(23).nextBytes(64 * KIB))
        val rec = reader.record()
        assertThrows(SourceChanged::class.java) {
            TransferEngine(rec, Memory(reader.data.size), Control()) {}.transfer(listOf(reader)) {
                reader.version = reader.version.copy(index = 1)
            }
        }
    }

    @Test fun zeroReadEofAndDisconnectDoNotMarkPart() {
        for (kind in 0..2) {
            val reader = object : TestReader(ByteArray(MIB)) {
                override fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int {
                    if (length > 64 * KIB) {
                        if (kind == 2) throw IOException("network")
                        return -kind
                    }
                    return super.read(at, buffer, start, length)
                }
            }
            val rec = reader.record()
            val problem = assertThrows(ReadFailure::class.java) {
                TransferEngine(rec, Memory(MIB), Control()) {}.transfer(listOf(reader))
            }
            assertTrue(problem.retryable())
            assertEquals(0L, rec.completed())
        }
    }

    @Test fun diskErrorDoesNotRetryOrCheckpointUnwrittenData() {
        val reader = TestReader(ByteArray(MIB))
        val rec = reader.record()
        val broken = object : Memory(MIB) {
            override fun write(at: Long, data: ByteArray, size: Int) = throw IOException("disk")
        }
        val problem = assertThrows(LocalFailure::class.java) {
            TransferEngine(rec, broken, Control()) { fail("unexpected commit") }.transfer(listOf(reader))
        }
        assertFalse(problem.retryable())
        assertEquals(0L, rec.completed())
    }

    @Test fun corruptTruncatedOrExtendedCheckpointRejected() {
        val encoded = TestReader(ByteArray(7)).record().encode()
        assertThrows(Exception::class.java) { encoded.copyOf(encoded.size - 1).restore() }
        assertThrows(Exception::class.java) { (encoded + 0).restore() }
        encoded[11]++
        assertThrows(Exception::class.java) { encoded.restore() }
    }

    @Test fun aboveFourGiBRealFileOffsetsAndTail() {
        val base = 4L * 1024 * MIB
        val tail = Random(35).nextBytes(11003)
        val size = base + tail.size
        val file = Files.createTempDirectory("duoshelf-offset-").resolve("sparse.bin")
        try {
            // Positional file I/O with a sparse gap. No multi-GB allocation or transfer.
            java.nio.channels.FileChannel.open(file, StandardOpenOption.SPARSE, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.READ).use { channel ->
                val out = object : Destination {
                    override val length get() = channel.size()
                    override fun write(at: Long, data: ByteArray, size: Int) {
                        assertEquals(base, at)
                        assertEquals(size, channel.write(java.nio.ByteBuffer.wrap(data, 0, size), at))
                    }
                    override fun sync() { channel.force(true) }
                    override fun read(at: Long, data: ByteArray, size: Int) =
                        channel.read(java.nio.ByteBuffer.wrap(data, 0, size), at)
                    override fun close() {}
                }
                val source = object : TestReader(tail) {
                    init { version = version.copy(size = size) }
                    override fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int {
                        for (i in 0 until length) {
                            buffer[start + i] = if (at + i < base) 0 else tail[(at + i - base).toInt()]
                        }
                        return length
                    }
                }
                val rec = source.record()
                for (i in 0 until rec.parts.lastIndex) rec.parts[i] = ByteArray(32)
                TransferEngine(rec, out, Control()) {}.transfer(listOf(source))
                assertEquals(size, rec.completed())
                val result = ByteArray(tail.size)
                assertEquals(size, channel.size())
                assertEquals(result.size, out.read(base, result, result.size))
                assertArrayEquals(tail, result)
            }
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(file.parent)
        }
    }

    @Test fun benchmarkUsesSameRangeAndHonorsServerCeiling() {
        val reader = TestReader(Random(1).nextBytes(5 * MIB + 9), 256 * KIB)
        val ranges = mutableSetOf<Pair<Long, Long>>()
        val log = Benchmark(listOf(reader), Control()).run(MIB.toLong(),
            onStart = { _, at, count -> ranges += at to count })
        assertEquals(1, ranges.size)
        assertEquals(Benchmark.widths, log.take(5).map { it.plan.workers })
        assertTrue(log.all { it.bytes == MIB.toLong() && it.plan.request <= reader.maxRead })
        val results = listOf(Trial(Plan(8), 100, 100), Trial(Plan(4), 98, 100), Trial(Plan(1), 93, 100))
        assertEquals(4, Benchmark.choose(results).plan.workers)
    }

    @Test fun boundedMemoryAndSafePaths() {
        for (i in 1..16) {
            val p = Plan(i, 2 * MIB).bounded(8 * MIB)
            assertTrue(p.workers * p.request <= BUFFER_BUDGET)
        }
        for (w in listOf(0, 17)) assertThrows(IllegalArgumentException::class.java) { Plan(w) }
        for (s in listOf("..", "dir\\..\\x", "a/b", "a:stream", "\\x", "x\u0000z")) {
            assertThrows(IllegalArgumentException::class.java) { remote.copy(path = s) }
        }
    }

    @Test fun sessionPoolOpensAtMostFourAndClosesAll() {
        val active = AtomicInteger()
        Sources {
            active.incrementAndGet()
            object : TestReader(ByteArray(2)) { override fun close() { active.decrementAndGet() } }
        }.use {
            assertEquals(1, it.obtain(1, Control()).size)
            assertEquals(4, it.obtain(16, Control()).size)
            assertEquals(2, it.obtain(2, Control()).size)
            assertEquals(4, active.get())
        }
        assertEquals(0, active.get())
    }
}
