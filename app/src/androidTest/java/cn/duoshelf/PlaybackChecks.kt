package cn.duoshelf

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.system.measureNanoTime

/** The two synthetic names map to the SAME virtual object. These bytes test I/O, not codecs. */
internal class PlaybackChecks(private val app: Context, private val note: (String) -> Unit) {
    private val size = (1L shl 32) + 11003
    private val bytes = ByteArray(128 * KIB)
    private val store = Connections(app)

    private fun open(uri: Uri) = checkNotNull(app.contentResolver.openFileDescriptor(uri, "r"))
        .also { check(it.statSize == size) }

    internal fun verify(fd: ParcelFileDescriptor, offset: Long, request: Int) {
        val n = Os.pread(fd.fileDescriptor, bytes, 0, request, offset)
        check(n == minOf(request.toLong(), size - offset).toInt()) { "Length at $offset was $n" }
        for (i in 0 until n) {
            val k = ((offset + i) % 1048583).toInt()
            check(bytes[i] == (k * 37 + (k shr 7) + (k shr 14) * 29).toByte()) { "Wrong byte at " + (offset+i) }
        }
    }

    private fun measure(uri: Uri, label: String, request: Int, start: Long): String {
        val before = SystemClock.elapsedRealtime()
        val timings = mutableListOf<Long>()
        val digest = sha256()
        val first: Long
        open(uri).use { fd ->
            verify(fd, 0, 4096)
            first = SystemClock.elapsedRealtime() - before
            verify(fd, size - 93, 4096)
            verify(fd, (1L shl 32) - 2171, 8192)
            verify(fd, size, 1)
            repeat(12 * MIB / request) { i ->
                val at = start + i.toLong() * request
                timings += measureNanoTime {
                    check(Os.pread(fd.fileDescriptor, bytes, 0, request, at) == request)
                }
                digest.update(bytes, 0, request)
            }
            val seeks = listOf(1601L, 2003L, 1L, 3005L, 127L, 3821L, 109L, 2059L).map {
                measureNanoTime { verify(fd, it * MIB + 4701, 4096) }
            }
            fun ms(ns: Long) = (ns / 100_000) / 10.0
            val time = timings.sum()
            val speed = (12L * MIB * 10_000 / time) / 10.0
            val p95 = timings.sorted()[timings.size * 95 / 100]
            val reopen = measureNanoTime { open(uri).use { verify(it, 0, 4096) } }
            note("$label req=" + request / KIB + "KiB first=" + first + "ms " +
                "12MiB=" + ms(time) + "ms " + speed + "MB/s p95=" + ms(p95) + "ms " +
                "seekMedian=" + ms(seeks.sorted()[seeks.size / 2]) + "ms reopen=" + ms(reopen) + "ms")
        }
        return digest.digest().hex()
    }

    /** Optional manual cross-player test. Only the stock AVD can reach this loopback fixture. */
    fun play(runner: android.app.Instrumentation, login: Login, mode: String) {
        check(login.server.host == "10.0.2.2" && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val pkg = when (mode) {
            "vlc" -> "org.videolan.vlc"
            "next" -> "dev.anilbeesetti.nextplayer"
            "chooser" -> null
            else -> error("Unknown player mode")
        }
        val profile = Profile(UUID.randomUUID().toString(), "AVD media test", login.server, login.user)
        val clip = Smb.list(login, "sample", "").items.single { it.name == "DuoShelf-bars.mp4" }
        val screen = runner.startActivitySync(android.content.Intent(app, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val stop = java.io.File(app.cacheDir, "end-player-test")
        stop.delete()
        try {
            store.remember(profile, login)
            val item = ViewerFile(clip, remote = Remote(login.server, "sample", clip.name), profile = profile.id)
            runner.runOnMainSync {
                if (pkg == null) screen.openElsewhere(item, choose = true)
                else screen.startActivity(item.intent(screen).setPackage(pkg))
            }
            note("Requested a synthetic clip in ${pkg ?: mode} for observation (not a playback assertion)")
            val deadline = SystemClock.elapsedRealtime() + 210_000
            while (!stop.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(500)
        } finally {
            stop.delete()
            store.disconnect(profile.id, true)
            runner.runOnMainSync { screen.finish() }
        }
    }

    /** A descriptor must be stat-able without even contacting the server during AppFuse open. */
    private fun noNetworkInStat(profile: Profile) {
        for (name in listOf("DuoShelf-ranges.mkv", "DuoShelf-large.bin")) {
            val checks = java.util.concurrent.atomic.AtomicInteger()
            val target = Remote(profile.server, "sample", name)
            val stale = ViewerFile(Item(name, false, size + 1L, 0), remote = target, profile = profile.id)
            stale.open(app, valid = { checks.incrementAndGet(); true }, token = UUID.randomUUID().toString()).use {
                repeat(6) { _ -> check(it.statSize == size + 1L) }
                check(checks.get() == 1) { "Stat touched the session or re-entered the grant lock" }
                assertUnreadBlocked(it)
                check(checks.get() > 1)
            }
            val missing = target.copy(path = child("absent", name))
            stale.copy(remote = missing).open(app, token = UUID.randomUUID().toString()).use {
                check(it.statSize == size + 1L)
                assertUnreadBlocked(it)
            }
        }
        note("AppFuse stat stayed local for SMB media and documents. Missing files and changed lengths blocked on read")
    }

    /** Hold a real read inside the shared SMB session. A second open must not wait for that lock. */
    private fun reopenWhileReading(profile: Profile) {
        if (profile.server.host != "10.0.2.2" || android.os.Build.HARDWARE !in setOf("ranchu", "goldfish")) return
        val name = "DuoShelf-ranges.mkv"
        val remote = Remote(profile.server, "sample", name)
        val file = ViewerFile(Item(name, false, size, 0), remote = remote, profile = profile.id)
        val token = UUID.randomUUID().toString()
        val key = PlaybackKey(profile.id, remote, token)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val lease = PlaybackSessions.acquire(key, { true }) {
            entered.countDown()
            check(resume.await(8, TimeUnit.SECONDS)) { "Second descriptor waited for the pending SMB read" }
            store.login(profile.id).use { Smb.open(it, remote, playback = true) }
        }
        checkNotNull(lease).use {
            file.open(app, token = token).use { first ->
                val read = FutureTask<Unit> { verify(first, 9L * MIB + 131, 4096) }
                Thread(read, "DuoShelf-test-read").apply { isDaemon = true }.start()
                try {
                    check(entered.await(10, TimeUnit.SECONDS)) { "Read did not enter the shared session" }
                    val start = SystemClock.elapsedRealtime()
                    file.open(app, token = token).use { second ->
                        repeat(6) { check(second.statSize == size) }
                        val delay = SystemClock.elapsedRealtime() - start
                        check(!read.isDone) { "Shared read ended before stat was served" }
                        resume.countDown()
                        read.get(35, TimeUnit.SECONDS)
                        verify(second, 17L * MIB + 57, 4096)
                        note("Second AppFuse open and stat took " + delay + "ms during a stalled SMB read. Both reads verified")
                    }
                } finally {
                    resume.countDown()
                }
            }
        }
    }

    /** Measure actual callback invocations, separately from bytes already in the OS page cache. */
    private fun cacheBoundary(profile: Profile) {
        val name = "DuoShelf-ranges.mkv"
        val item = ViewerFile(Item(name, false, size, 0), remote = Remote(profile.server, "sample", name),
            profile = profile.id)
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        val checks = java.util.concurrent.atomic.AtomicInteger()
        val at = 250L * MIB
        item.open(app, valid = { checks.incrementAndGet(); allowed.get() }, token = UUID.randomUUID().toString()).use {
            verify(it, at, 4096)
            allowed.set(false)
            val before = checks.get()
            val replay = runCatching { Os.pread(it.fileDescriptor, bytes, 0, 4096, at) }.getOrNull()
            val after = checks.get()
            if (replay != null && replay > 0) check(after == before)
            note("After revoke: delivered range replay=" + (replay ?: 0) + " bytes, app checks=" + (after-before))
            assertUnreadBlocked(it)
            check(checks.get() > after)
        }
    }

    private fun assertUnreadBlocked(fd: ParcelFileDescriptor) {
        val error = runCatching { Os.pread(fd.fileDescriptor, bytes, 0, 4096, 2193L * MIB) }.exceptionOrNull()
        check(error is android.system.ErrnoException && error.errno in listOf(
            android.system.OsConstants.EIO, android.system.OsConstants.ENODEV, android.system.OsConstants.EBADF)) {
            "Expected kernel read error at an unread position, got $error"
        }
    }

    fun run(login: Login) {
        val profile = Profile(UUID.randomUUID().toString(), "Playback fixture", login.server, login.user)
        fun uri(name: String): Uri = checkNotNull(ViewerFile(Item(name, false, size, 0),
            remote = Remote(login.server, "sample", name), profile = profile.id).intent(app).data)
        try {
            store.remember(profile, login)
            reopenWhileReading(profile)
            noNetworkInStat(profile)
            open(uri("DuoShelf-reopen.mkv")).use {
                verify(it, 0, 4096)
                verify(it, 20L * MIB + 9, 128 * KIB)
                note("Recovered from injected STATUS_FILE_CLOSED and checked 128KiB at new position")
            }
            val direct = uri("DuoShelf-large.bin")
            val media = uri("DuoShelf-ranges.mkv")
            for (kb in listOf(128, 32, 128)) {
                val at = (kb * MIB).toLong()
                val a = measure(direct, "Direct", kb * KIB, at)
                val b = measure(media, "Media", kb * KIB, at)
                val expected = if (kb == 32)
                    "74df37b05137a32699ab0b5e40cd9c3c44dfc8da703d6560a5f96f3764bb2de1" else
                    "0a9383a8a876bca97a8874852e28b3599bd75306d514ad81f87d50eb5177f840"
                check(a == expected && b == expected)
                note("12MiB match sha256=$a")
            }
            cacheBoundary(profile)
            open(direct).use { a ->
                open(media).use { b ->
                    for (fd in listOf(a,b)) verify(fd, 0, 8192)
                    SystemClock.sleep(30_000)
                    fun probe(fd: ParcelFileDescriptor, label: String): Boolean {
                        val before = SystemClock.elapsedRealtime()
                        val res = runCatching { verify(fd, 321L * MIB + 93, 8192) }
                        val outcome = res.exceptionOrNull()?.let { it.javaClass.simpleName + " " + it.message } ?: "OK"
                        note("$label resume after 30s=$outcome in " + (SystemClock.elapsedRealtime() - before) + "ms")
                        return res.isSuccess
                    }
                    check(probe(a, "Direct")) { "SMB document failed after idle" }
                    check(probe(b, "Media")) { "Playback failed after idle" }
                    store.disconnect(profile.id, true)
                    assertUnreadBlocked(a)
                    assertUnreadBlocked(b)
                    check(runCatching { open(media).close() }.isFailure)
                    note("Unread positions on both existing descriptors and repeat open blocked after logout")
                }
            }
        } finally {
            store.disconnect(profile.id, true)
        }
    }
}
