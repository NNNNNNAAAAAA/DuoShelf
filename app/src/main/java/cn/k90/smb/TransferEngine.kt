package cn.k90.smb

import java.io.EOFException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

// A short positive SMB READ is legal, for example when fewer credits are available.
internal fun Reader.fill(at: Long, buffer: ByteArray, length: Int, control: Control) {
    var offset = 0
    while (offset < length) {
        control.check()
        val limit = minOf(length - offset, maxRead)
        val count = try {
            read(at + offset, buffer, offset, limit)
        } catch (e: Exception) {
            throw ReadFailure(e)
        }
        if (count !in 1..limit) throw ReadFailure(EOFException("文件提前结束或返回长度异常"))
        offset += count
    }
}

fun Reader.fingerprint(size: Long, control: Control): String {
    val digest = sha256()
    val buffer = ByteArray(minOf(64L * KIB, size).toInt())
    val lastStart = size - buffer.size
    for (offset in setOf(0L, lastStart / 2, lastStart)) {
        fill(offset, buffer, buffer.size, control)
        digest.update(buffer)
    }
    return digest.digest().hex()
}

fun Reader.confirm(record: Record, control: Control) {
    if (stamp() != record.stamp || fingerprint(record.stamp.size, control) != record.sample) {
        throw SourceChanged()
    }
}

// One bounded loop per worker. No futures, buffers or queued jobs per file segment.
// All writers must stop before a descriptor can be closed or a retry can start.
internal fun parallel(
    workers: Int,
    control: Control,
    body: (worker: Int, running: () -> Boolean) -> Unit
) {
    val pool = Executors.newFixedThreadPool(workers)
    val error = AtomicReference<Throwable?>()
    val finished = CountDownLatch(workers)
    try {
        repeat(workers) { n ->
            pool.execute {
                try {
                    body(n) { error.get() == null && control.reason == null }
                } catch (problem: Throwable) {
                    error.compareAndSet(null, problem)
                } finally {
                    finished.countDown()
                }
            }
        }
        finished.await()
    } finally {
        pool.shutdown()
        while (!pool.isTerminated) {
            pool.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS)
        }
    }
    control.check()
    error.get()?.let { throw it }
}

internal inline fun <T> storage(block: () -> T): T = try {
    block()
} catch (e: LocalFailure) {
    throw e
} catch (e: Exception) {
    throw LocalFailure("本地文件读写失败，请检查可用空间和下载目录", e)
}

class TransferEngine(
    private val record: Record,
    private val output: Destination,
    private val control: Control,
    private val save: (Record) -> Unit
) {
    private val size = record.stamp.size
    private var dirty = 0
    private var lastSave = System.nanoTime()

    @Synchronized
    private fun commit(index: Int, hash: ByteArray) {
        record.parts[index] = hash
        dirty++
        if (dirty >= 32 || System.nanoTime() - lastSave >= 3_000_000_000L) checkpoint()
    }

    // Only completed parts are trusted, and their data is durable before the map.
    @Synchronized
    private fun checkpoint() {
        if (dirty == 0) return
        storage {
            output.sync()
            save(record)
        }
        dirty = 0
        lastSave = System.nanoTime()
    }

    fun transfer(readers: List<Reader>, onWritten: (Int) -> Unit = {}) {
        require(readers.isNotEmpty())
        val plan = record.plan.bounded(readers.minOf { it.maxRead })
        readers.forEach { if (it.stamp() != record.stamp) throw SourceChanged() }
        readers.first().confirm(record, control)
        val next = AtomicInteger()
        try {
            if (record.parts.isNotEmpty()) parallel(minOf(plan.workers, record.parts.size), control) { worker, running ->
                val reader = readers[worker % readers.size]
                val buffer = ByteArray(plan.request)
                val digest = sha256()
                while (running()) {
                    val index = next.getAndIncrement()
                    if (index >= record.parts.size) break
                    if (record.parts[index] != null) continue
                    var position = index.toLong() * PART
                    var left = partSize(index, size)
                    while (left > 0 && running()) {
                        val count = minOf(left, buffer.size)
                        reader.fill(position, buffer, count, control)
                        digest.update(buffer, 0, count)
                        storage { output.write(position, buffer, count) }
                        onWritten(count)
                        left -= count
                        position += count
                    }
                    if (left == 0) commit(index, digest.digest())
                }
            }
            control.check()
            readers.first().confirm(record, control)
            if (record.parts.any { it == null }) throw LocalFailure("下载分片不完整")
        } finally {
            checkpoint()
        }
    }

    // Resume rechecks local data. Final verification produces the ordinary whole-file SHA-256
    // and separately compares every local part to the digest computed on the SMB input.
    fun verify(final: Boolean, onChecked: (Long) -> Unit = {}): String {
        val length = storage { output.length }
        if (length > size) throw LocalFailure("临时文件长度异常，无法安全续传")
        val buffer = ByteArray(512 * KIB)
        val partDigest = sha256()
        val whole = sha256()
        var checked = 0L
        var invalid = 0
        try {
            record.parts.forEachIndexed { index, expected ->
                control.check()
                if (expected == null) {
                    if (final) throw LocalFailure("仍有分片未完成")
                    return@forEachIndexed
                }
                var position = index.toLong() * PART
                var left = partSize(index, size)
                partDigest.reset()
                while (left > 0 && position < length) {
                    control.check()
                    val want = minOf(buffer.size, left)
                    val n = storage { output.read(position, buffer, want) }
                    if (n !in 1..want) throw LocalFailure("读取本地分片时发生错误")
                    partDigest.update(buffer, 0, n)
                    if (final) whole.update(buffer, 0, n)
                    position += n
                    checked += n
                    left -= n
                    onChecked(checked)
                }
                if (left != 0 || !partDigest.digest().contentEquals(expected)) {
                    record.parts[index] = null
                    invalid++
                    dirty++
                }
            }
        } finally {
            checkpoint()
        }
        if (!final) return ""
        if (invalid > 0 || length != size) throw LocalFailure("本地校验未通过，继续下载可修复损坏分片")
        val hash = whole.digest().hex()
        if (record.expected.isNotEmpty() && record.expected != hash) {
            throw LocalFailure("与指定 SHA-256 不符，未发布。实际值 $hash")
        }
        return hash
    }
}
