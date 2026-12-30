package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random

class SmbPlaybackTest : LocalizedTest() {
    private val page = SmbPlayback.PAGE
    private val large = Stamp((1L shl 32) + 11003, 1, 2, 3, 4, "server")
    private fun byte(at: Long): Byte = (at xor (at ushr 7) xor (at ushr 26)).toByte()

    private inner class Source(
        val id: Stamp = large,
        override val maxRead: Int = page,
        val short: Int = maxRead,
        val before: (Long) -> Unit = {}
    ) : Reader {
        val calls = AtomicInteger()
        val closed = AtomicBoolean()
        var badStamp = false
        override fun stamp(): Stamp {
            if (badStamp) throw IOException("stat")
            return id
        }
        override fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int {
            check(!closed.get())
            check(length in 1..maxRead && at >= 0 && at + length <= id.size)
            calls.incrementAndGet()
            before(at)
            val amount = minOf(short, length)
            repeat(amount) { i -> buffer[start + i] = byte(at + i) }
            return amount
        }
        override fun close() { closed.set(true) }
    }

    private fun expect(s: SmbPlayback, at: Long, n: Int, length: Long = large.size) {
        val data = ByteArray(n + 11) { 0x7f }
        val count = minOf(n.toLong(), (length - at).coerceAtLeast(0)).toInt()
        assertEquals(count, s.read(at, n, data))
        for (i in 0 until count) {
            if (data[i] != byte(at + i)) fail("Mismatch at " + (at + i))
        }
        check((count until data.size).all { data[it].toInt() == 0x7f })
    }

    @Test fun advertisedSizeIsCheckedBeforeFirstByteEvenOnSharedHandle() {
        val source = Source()
        SmbPlayback({ true }, { source }).use { playback ->
            val buffer = ByteArray(4096)
            assertThrows(SourceChanged::class.java) {
                playback.read(0, buffer.size, buffer, large.size - 1)
            }
            assertEquals(0, source.calls.get())
            assertEquals(buffer.size, playback.read(0, buffer.size, buffer, large.size))
            val calls = source.calls.get()
            assertThrows(SourceChanged::class.java) {
                playback.read(0, buffer.size, buffer, large.size + 1)
            }
            assertEquals(calls, source.calls.get())
        }
        assertTrue(source.closed.get())
    }

    @Test fun shuffledOffsetsShortResponsesAndOverFourGiB() {
        val input = Source(maxRead = 64 * KIB, short = 6101)
        SmbPlayback({ true }, { input }).use { s ->
            assertEquals(large.size, s.size())
            for (at in listOf(0L, 3L, page - 7L, (1L shl 32) - 8001, 1L shl 32,
                large.size - 1, large.size, Long.MAX_VALUE)) expect(s, at, 91 * KIB)
            val random = Random(527)
            repeat(60) { expect(s, random.nextLong(large.size), random.nextInt(page + 2000)) }
            assertThrows(IllegalArgumentException::class.java) { s.read(-1, 1, ByteArray(1)) }
            assertEquals(3, s.read(0, 100, ByteArray(3)))
        }
        assertTrue(input.closed.get())
    }

    @Test fun zeroAndSmallFilesDoNotReadPastTheEnd() {
        for (size in listOf(0L, 1L, 4095L, 65_551L, 262_144L)) {
            val src = Source(large.copy(size = size))
            SmbPlayback({ true }, { src }).use {
                expect(it, 0, page + 1, size)
                val calls = src.calls.get()
                expect(it, size, 1, size)
                assertEquals(calls, src.calls.get())
                if (size == 0L) assertEquals(0, calls)
            }
        }
    }

    @Test fun parallelPagesMayCompleteOutOfOrderAndSeekBypassesTheQueue() {
        val blocked = CountDownLatch(1)
        val later = CountDownLatch(2)
        val release = CountDownLatch(1)
        val src = Source { at ->
            if (at == page.toLong()) {
                blocked.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            if (at in (page * 2L)..(page * 3L)) later.countDown()
        }
        SmbPlayback({ true }, { src }).use { s ->
            try {
                expect(s, 0, page / 2)
                expect(s, page / 2L, page / 2)
                assertTrue(blocked.await(3, TimeUnit.SECONDS))
                assertTrue(later.await(3, TimeUnit.SECONDS))
                expect(s, page * 90L, page / 2)
                expect(s, page * 2L, page / 2)
            } finally { release.countDown() }
            expect(s, page.toLong(), page * 2)
        }
    }

    @Test fun randomProbesDoNotReadAheadAndRepeatedOpensCanReuseTheHeader() {
        val src = Source()
        SmbPlayback({ true }, { src }).use { s ->
            repeat(10) { expect(s, 0, 4096) }
            assertEquals(1, src.calls.get())
            repeat(24) { expect(s, 10L * page * (it+1), 128 * KIB) }
            assertEquals(25, src.calls.get())
            expect(s, 10L * page, 128 * KIB)
            assertEquals(26, src.calls.get()) // LRU ejected the oldest page
        }
    }

    @Test fun hotCacheStillChecksAuthorization() {
        val allowed = AtomicBoolean(true)
        val src = Source()
        SmbPlayback(allowed::get, { src }).use {
            expect(it, 0, 4096)
            allowed.set(false)
            assertThrows(Stopped::class.java) { it.size() }
            assertThrows(Stopped::class.java) { it.read(0, 4096, ByteArray(4096)) }
            assertEquals(1, src.calls.get())
        }
    }

    @Test fun permissionLostDuringIoDoesNotReturnTheResult() {
        val ok = AtomicBoolean(true)
        val src = Source { ok.set(false) }
        SmbPlayback(ok::get, { src }).use {
            assertThrows(Stopped::class.java) { it.read(0, 64, ByteArray(64)) }
        }
    }

    @Test fun oneReconnectAfterAPartialReadOnlyReusesTheSameIdentity() {
        for (ahead in listOf(false, true)) {
            val first = Source(maxRead = 64 * KIB) { if (it >= 65536) throw IOException("offline") }
            val second = Source()
            val opens = AtomicInteger()
            SmbPlayback({ true }, { if (opens.incrementAndGet() == 1) first else second }, ahead).use {
                expect(it, 0, page)
                assertEquals(2, opens.get())
                assertTrue(first.closed.get())
            }
            assertTrue(second.closed.get())
        }
    }

    @Test fun changedFileOrServerNeverMixesBytes() {
        for (other in listOf(large.copy(size = 1294932), large.copy(serverId = "other"), large.copy(index = 5),
            large.copy(changed = 21), large.copy(created = 22), large.copy(modified = 23))) {
            val first = Source { throw IOException() }
            val second = Source(other)
            var opens = 0
            SmbPlayback({ true }, { if (++opens == 1) first else second }).use {
                assertThrows(SourceChanged::class.java) { it.read(0, page, ByteArray(page)) }
            }
            assertEquals(2, opens)
            assertEquals(0, second.calls.get())
            assertTrue(first.closed.get() && second.closed.get())
        }
    }

    @Test fun retryIsBoundedAndNeverRetriesAccessErrors() {
        for (cause in listOf(IOException(), SecurityException(), RemoteProblem("no"))) {
            var opens = 0
            SmbPlayback({ true }, { opens++; Source { throw cause } }).use {
                assertThrows(ReadFailure::class.java) { it.read(0, page, ByteArray(page)) }
                assertEquals(if (cause is SecurityException || cause is RemoteProblem) 1 else 2, opens)
            }
        }
    }

    @Test fun failedStatReleasesTheHandleAndDoesNotPublishABogusSize() {
        val bad = Source().apply { badStamp = true }
        val fresh = Source()
        var opens = 0
        SmbPlayback({ true }, { if (++opens == 1) bad else fresh }).use {
            assertThrows(IOException::class.java) { it.size() }
            assertTrue(bad.closed.get())
            assertEquals(large.size, it.size())
            expect(it, 128, 8192)
        }
    }

    @Test fun closeWhileReadIsInFlightSuppressesDelivery() {
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        val src = Source { started.countDown(); check(done.await(4, TimeUnit.SECONDS)) }
        val reader = SmbPlayback({ true }, { src })
        val error = AtomicReference<Throwable?>()
        val worker = thread {
            error.set(runCatching { reader.read(0, 4096, ByteArray(4096)) }.exceptionOrNull())
        }
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            reader.revoke()
        } finally { done.countDown() }
        worker.join(3000)
        reader.close()
        assertTrue(error.get() is Stopped)
        assertTrue(src.closed.get())
        assertThrows(Stopped::class.java) { reader.size() }
    }

    @Test fun shareOnlyTheSameGrantCapMemoryAndRevokeAllItsLeases() {
        val remote = Remote(Server("fixture.invalid"), "sample", "a.mp4")
        val key = PlaybackKey("one", remote, "token")
        val alt = key.copy(profile = "two", token = "two")
        fun lease(id: PlaybackKey) = checkNotNull(PlaybackSessions.acquire(id, { true }, { Source() }))
        val a = lease(key)
        val b = lease(key)
        val c = lease(alt)
        val d = lease(key.copy(token = "mount/another"))
        val e = lease(key.copy(remote = remote.copy(path = "b.mp4")))
        try {
            assertSame(a.stream, b.stream)
            assertNotSame(a.stream, c.stream)
            assertNotSame(a.stream, d.stream)
            assertNotSame(a.stream, e.stream)
            assertNull(PlaybackSessions.acquire(key.copy(token = "overflow"), { true }, { Source() }))
            a.close()
            a.close()
            expect(b.stream, 0, 128)
            PlaybackSessions.revokeToken("mount/another")
            assertThrows(Stopped::class.java) { d.stream.size() }
            expect(b.stream, 0, 128)
            PlaybackSessions.revokeProfile("one")
            assertThrows(Stopped::class.java) { b.stream.size() }
            assertThrows(Stopped::class.java) { e.stream.size() }
            expect(c.stream, 0, 128)
        } finally {
            listOf(a,b,c,d,e).forEach { it.close() }
            PlaybackSessions.revokeProfile("one")
            PlaybackSessions.revokeProfile("two")
        }
    }

    @Test fun repeatedOpenSurvivesBriefGapButLastLeaseReleasesTheRemoteHandle() {
        val key = PlaybackKey("short", Remote(Server("fixture.invalid"), "sample", "a.mp4"), "short")
        val src = Source()
        try {
            val a = checkNotNull(PlaybackSessions.acquire(key, { true }, { src }))
            expect(a.stream, 0, 2048)
            a.close()
            checkNotNull(PlaybackSessions.acquire(key, { true }, { fail("unexpected reopen"); src })).use {
                assertSame(a.stream, it.stream)
                expect(it.stream, 0, 2048)
                assertEquals(1, src.calls.get())
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!src.closed.get() && System.nanoTime() < deadline) Thread.sleep(25)
            assertTrue(src.closed.get())
            assertThrows(Stopped::class.java) { a.stream.size() }
        } finally { PlaybackSessions.revokeProfile(key.profile) }
    }

    @Test fun sequentialRequestsAreCoalescedWithBoundedSpeculation() {
        val src = Source()
        val count = 98
        SmbPlayback({ true }, { src }).use {
            for (i in 0 until count) expect(it, i.toLong() * page / 2, page / 2)
            assertTrue(src.calls.get() in (count / 2)..(count / 2 + SmbPlayback.AHEAD))
        }
    }

    @Test fun failureOnAnUnneededPageDoesNotInterruptCurrentPlayback() {
        val failed = CountDownLatch(1)
        val src = Source { at ->
            if (at == page * 2L) {
                failed.countDown()
                throw IOException("offline during read-ahead")
            }
        }
        SmbPlayback({ true }, { src }).use {
            expect(it, 0, page / 2)
            expect(it, page / 2L, page / 2)
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            expect(it, page.toLong(), page / 2)
            expect(it, page * 30L, 4096)
            assertFalse(src.closed.get())
        }
    }
}
