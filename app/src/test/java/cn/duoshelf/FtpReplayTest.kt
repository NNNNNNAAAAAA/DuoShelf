package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** No network: present a fresh stream with independently controlled content at each open. */
class FtpReplayTest : LocalizedTest() {
    private val data = ByteArray(640 * KIB + 37) { (it * 199 + 17).toByte() }
    private val split = 521_117

    private class Fixture(private val original: ByteArray, private val streams: List<ByteArray>,
                          override val replayEarlyEof: Boolean = true) : StreamReader() {
        var opens = 0
        var changed = false
        override fun streamAt(position: Long): InputStream {
            assertEquals(0L, position)
            return ByteArrayInputStream(streams[opens++])
        }
        override fun stamp(): Stamp {
            resetStream()
            return Stamp(original.size.toLong(), if (changed && opens != 0) 23 else 17, 0, 0, 0, "test")
        }
    }

    @Test fun reopensAtStartWithoutDuplicatingBytesOrProgress() {
        for (end in listOf(0, 1, split, data.lastIndex)) {
            val reader = Fixture(data, listOf(data.copyOf(end), data))
            val output = ByteArrayOutputStream()
            var count = 0
            val result = reader.digest(data.size.toLong(), Control(), output) { count += it }
            assertEquals(data.size, count)
            assertArrayEquals(data, output.toByteArray())
            assertEquals(sha256().digest(data).hex(), result.sha)
            assertEquals(2, reader.opens)
        }
    }

    @Test fun sameLengthAndTimeButDifferentPrefixIsRejected() {
        val altered = data.clone().apply { this[split - 1] = (this[split - 1] + 1).toByte() }
        val reader = Fixture(data, listOf(data.copyOf(split), altered))
        val out = ByteArrayOutputStream()
        val failure = assertThrows(RemoteProblem::class.java) {
            reader.digest(data.size.toLong(), Control(), out)
        }
        assertTrue(failure.message.orEmpty().contains("内容不一致"))
        assertArrayEquals(data.copyOf(split), out.toByteArray())
    }

    @Test fun changedMetadataStopsBeforeReopening() {
        val reader = Fixture(data, listOf(data.copyOf(split))).apply { changed = true }
        assertThrows(RemoteProblem::class.java) { reader.digest(data.size.toLong(), Control()) }
        assertEquals(1, reader.opens)
    }

    @Test fun twoShortStreamsStopEvenIfSecondGotFarther() {
        for (next in listOf(100, split, split + 123)) {
            val reader = Fixture(data, listOf(data.copyOf(split), data.copyOf(next)))
            assertThrows(RemoteProblem::class.java) { reader.digest(data.size.toLong(), Control()) }
            assertEquals(2, reader.opens)
        }
    }

    @Test fun noReplayForOtherReadersOrLongPrefixes() {
        val other = Fixture(data, listOf(data.copyOf(split)), replayEarlyEof = false)
        assertThrows(RemoteProblem::class.java) { other.digest(data.size.toLong(), Control()) }
        assertEquals(1, other.opens)
        val large = ByteArray(8 * MIB + 2)
        val reader = Fixture(large, listOf(large.copyOf(large.lastIndex)))
        assertThrows(RemoteProblem::class.java) { reader.digest(large.size.toLong(), Control()) }
        assertEquals(1, reader.opens)
    }

    @Test fun cancellationStillWins() {
        val control = Control()
        val reader = Fixture(data, listOf(data.copyOf(split)))
        assertThrows(Stopped::class.java) {
            reader.digest(data.size.toLong(), control) { control.stop(Stop.CANCEL) }
        }
        assertEquals(1, reader.opens)
    }
}
