package cn.duoshelf

import java.io.File
import java.io.IOException
import java.io.InputStream

/** A provider may return short reads, but zero bytes for a positive request cannot make progress. */
private fun InputStream.readIncoming(buffer: ByteArray, start: Int, count: Int): Int {
    val n = try { read(buffer, start, count) } catch (e: IOException) {
        if (e is Stopped || e is LocalFailure) throw e
        throw LocalFailure(msg(R.string.file_short_read), e)
    }
    if (n != -1 && n !in 1..count) throw LocalFailure(msg(R.string.source_length_error))
    return n
}

/** Single-pass source for Reader.digest. Owns the stream and never seeks or buffers the whole file. */
internal class IncomingStream(input: InputStream, length: Long) : Reader {
    override val maxRead = 512 * KIB
    private val declared = Stamp(length, 0, 0, 0, 0, "incoming")
    private var source: InputStream? = input
    private var position = 0L
    private var announced = false
    private var verified = false
    private var failed = false

    private fun active(): InputStream {
        if (failed) throw LocalFailure(msg(R.string.source_length_error))
        return source ?: throw LocalFailure(msg(R.string.file_access_expired))
    }

    override fun stamp(): Stamp {
        val stream = active()
        // The first stamp must not consume even one byte, including for a declared empty file.
        if (announced && position == declared.size && !verified) {
            failed = true
            if (stream.readIncoming(ByteArray(1), 0, 1) != -1) throw LocalFailure(msg(R.string.length_changed))
            verified = true
            failed = false
        }
        announced = true
        return declared
    }

    override fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int {
        val stream = active()
        require(at == position && length in 0..maxRead && start in 0..buffer.size - length &&
            length.toLong() <= declared.size - position) { msg(R.string.source_length_error) }
        if (length == 0) return 0
        failed = true
        val n = stream.readIncoming(buffer, start, length)
        if (n == -1) throw LocalFailure(msg(R.string.transfer_eof))
        position += n
        failed = false
        return n
    }

    override fun close() {
        val stream = source ?: return
        source = null
        stream.close()
    }
}

/** Unknown lengths only. The caller owns the input and, on success, the temporary file. */
internal fun cacheIncoming(input: InputStream, directory: File, control: Control, maxBytes: Long): File {
    control.check()
    if (maxBytes < 0) throw LocalFailure(msg(R.string.low_space))
    val file = storage { File.createTempFile("incoming-", ".tmp", directory) }
    var complete = false
    try {
        file.outputStream().use { out ->
            val buffer = ByteArray(128 * KIB)
            var remaining = maxBytes
            while (true) {
                control.check()
                // Request at most one byte past the budget, even for zero or Long.MAX_VALUE.
                val want = minOf(remaining, buffer.size - 1L).toInt() + 1
                val n = input.readIncoming(buffer, 0, want)
                control.check()
                if (n == -1) break
                if (n > remaining) throw LocalFailure(msg(R.string.low_space))
                out.write(buffer, 0, n)
                remaining -= n
            }
        }
        control.check()
        complete = true
        return file
    } catch (e: IOException) {
        if (e is Stopped || e is LocalFailure) throw e
        throw LocalFailure(msg(R.string.local_io_failed), e)
    } finally {
        if (!complete) file.delete()
    }
}
