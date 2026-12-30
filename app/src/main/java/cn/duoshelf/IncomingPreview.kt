package cn.duoshelf

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.SequenceInputStream

/**
 * One provider may allow a single open or replace its data between opens. Retain the complete
 * preview when available. For a partial text or picture preview, match the prefix before copying.
 */
internal class IncomingPreview(private val expected: Long, private val memoryLimit: Int) : AutoCloseable {
    private var bytes: ByteArray? = null
    private var document: File? = null
    private var prefix = 0
    private var hash: ByteArray? = null
    private var closed = false

    val complete: Boolean @Synchronized get() = document != null || bytes != null
    @Synchronized fun size(): Long? = bytes?.size?.toLong() ?: document?.length()
    @Synchronized fun file(): File? = document
    @Synchronized fun open(): InputStream? {
        check(!closed)
        return bytes?.inputStream() ?: document?.inputStream()
    }

    /** Takes ownership of a completed, size-checked cache file. No duplicate copy of large documents. */
    @Synchronized fun keep(file: File) {
        if (closed) throw Stopped()
        check(document == null && bytes == null)
        if (expected >= 0 && file.length() != expected) throw LocalFailure(msg(R.string.length_changed))
        document = file
    }

    @Synchronized fun remember(data: ByteArray, limit: Int, directory: File) {
        if (closed) throw Stopped()
        if (bytes != null || document != null) return
        val complete = data.size < limit
        if (expected >= 0 && (data.size > expected || complete && data.size.toLong() != expected))
            throw LocalFailure(msg(R.string.length_changed))
        if (hash != null && (data.size != prefix || !sha256().digest(data).contentEquals(hash)))
            throw LocalFailure(msg(R.string.transfer_changed))
        if (!complete) {
            prefix = data.size
            hash = sha256().digest(data)
        } else if (data.size <= memoryLimit) {
            bytes = data
        } else {
            // Many separate previews in a batch must not grow the Java heap by 1 MiB per photo.
            document = cacheIncoming(data.inputStream(), directory, Control(), ArchiveNames.space(directory))
        }
    }

    fun checked(stream: InputStream, valid: () -> Boolean): InputStream {
        val (length, reference) = synchronized(this) { prefix to (hash ?: return stream) }
        try {
            val head = stream.previewPrefix(length, valid)
            if (head.size != length || !sha256().digest(head).contentEquals(reference))
                throw LocalFailure(msg(R.string.transfer_changed))
            return SequenceInputStream(ByteArrayInputStream(head), stream)
        } catch (e: Throwable) {
            runCatching { stream.close() }
            throw e
        }
    }

    @Synchronized override fun close() {
        closed = true
        document?.delete()
        document = null
        bytes = null
        hash = null
    }
}
