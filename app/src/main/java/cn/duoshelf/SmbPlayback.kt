package cn.duoshelf

import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One read-only SMB handle per media grant. Only the descriptor callbacks touch
 * the LRU and the cursor. Workers do positional READs and never take this lock.
 */
internal class SmbPlayback(
    private val allowed: () -> Boolean,
    private val open: () -> Reader,
    private val readAhead: Boolean = true
) : Closeable {
    companion object {
        const val PAGE = 256 * KIB
        const val PAGES = 12
        const val AHEAD = 3
        private val workers = ThreadPoolExecutor(4, 4, 15, TimeUnit.SECONDS,
            ArrayBlockingQueue(12), { r -> Thread(r, "DuoShelf-prefetch").apply { isDaemon = true } })
            .apply { allowCoreThreadTimeOut(true) }
    }

    private val pages = LinkedHashMap<Long, FutureTask<ByteArray>>(PAGES, 0.75f, true)
    private var reader: Reader? = null
    private var identity: Stamp? = null
    private var header: ByteArray? = null
    private var next = -1L
    private var control = Control()
    @Volatile private var closed = false

    private fun checkAccess() {
        if (closed || !allowed()) throw Stopped()
    }

    private fun connect(): Reader {
        checkAccess()
        reader?.let { return it }
        val fresh = open()
        try {
            val current = fresh.stamp()
            checkAccess()
            if (identity != null && identity != current) throw SourceChanged()
            identity = current
            reader = fresh
            return fresh
        } catch (e: Throwable) {
            runCatching { fresh.close() }
            throw e
        }
    }

    @Synchronized fun size(): Long {
        connect()
        return checkNotNull(identity).size
    }

    @Synchronized fun read(offset: Long, size: Int, data: ByteArray, expectedSize: Long? = null): Int {
        require(offset >= 0 && size >= 0)
        checkAccess()
        if (size == 0 || data.isEmpty()) return 0
        var retry = true
        while (true) {
            val input = connect()
            val length = checkNotNull(identity).size
            if (expectedSize != null && length != expectedSize) throw SourceChanged()
            if (offset >= length) return 0
            val n = minOf(length - offset, size.toLong(), data.size.toLong()).toInt()
            try {
                if (readAhead) copy(input, length, offset, n, data)
                else input.fill(offset, data, n, control)
                checkAccess()
                return n
            } catch (e: Exception) {
                if (!e.retryable()) throw e
                // Re-read the ENTIRE request after a disconnect, never combine two versions.
                reset()
                if (!retry) throw e
                retry = false
            }
        }
    }

    private fun copy(input: Reader, length: Long, offset: Long, n: Int, data: ByteArray) {
        val first = offset / PAGE * PAGE
        val last = (offset + n - 1) / PAGE * PAGE
        val sequential = next == offset
        if (!sequential) {
            // Keep completed header/index pages. Old queued work mustn't delay a new seek.
            pages.entries.removeAll { (at, job) -> at !in first..last && dropQueued(job) }
            // Small isolated probes (container magic, index, subtitle lookups) should
            // not wait for an entire page. Remember the header across repeat opens.
            if (n <= 64 * KIB && !pages.containsKey(first)) {
                val saved = header
                if (offset == 0L && saved != null && saved.size >= n) {
                    saved.copyInto(data, endIndex = n)
                } else {
                    input.fill(offset, data, n, control)
                    if (offset == 0L) header = data.copyOf(n)
                }
                next = offset + n
                return
            }
        }
        var written = 0
        while (written < n) {
            val position = offset + written
            val at = position / PAGE * PAGE
            val job = pages[at] ?: page(input, length, at)
            // FutureTask.run is a no-op if a worker has already started this exact page.
            // A foreground request can claim a queued page without waiting behind read-ahead.
            workers.remove(job)
            job.run()
            val block = try {
                job.get()
            } catch (e: ExecutionException) {
                pages.remove(at)
                throw e.cause ?: e
            }
            val start = (position - at).toInt()
            val take = minOf(n - written, block.size - start)
            block.copyInto(data, written, start, start + take)
            written += take
        }
        next = offset + n
        if (!sequential) return // Isolated probes should cost at most the pages they touch.
        for (i in 1..AHEAD) {
            val at = last + i * PAGE
            if (at >= length) break
            if (pages.containsKey(at)) continue
            val job = page(input, length, at)
            try {
                workers.execute(job)
            } catch (_: RejectedExecutionException) {
                pages.remove(at)
                break // Saturation only reduces speculation, never fails a foreground read.
            }
        }
    }

    private fun dropQueued(job: FutureTask<ByteArray>): Boolean {
        if (!workers.remove(job)) return false
        job.cancel(false)
        return true
    }

    private fun page(input: Reader, length: Long, at: Long): FutureTask<ByteArray> {
        if (pages.size == PAGES) {
            val eldest = pages.entries.iterator().next()
            pages.remove(eldest.key)
            dropQueued(eldest.value)
        }
        val generation = control
        return FutureTask {
            generation.check()
            checkAccess()
            val block = ByteArray(minOf(length - at, PAGE.toLong()).toInt())
            input.fill(at, block, block.size, generation)
            block
        }.also { pages[at] = it }
    }

    private fun reset() {
        control.stop(Stop.CANCEL)
        pages.values.forEach { dropQueued(it) }
        pages.clear()
        header = null
        next = -1
        val old = reader
        reader = null
        control = Control()
        runCatching { old?.close() }
    }

    fun revoke() { closed = true }

    override fun close() {
        revoke()
        synchronized(this) { reset() }
    }
}
