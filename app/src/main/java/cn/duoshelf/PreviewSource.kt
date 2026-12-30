package cn.duoshelf

import android.content.Context
import android.os.CancellationSignal
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Owned by a single preview activity. A retry or rotation retires the previous provider read. */
internal class PreviewRead {
    private var current: CancellationSignal? = null
    fun begin(file: ViewerFile): CancellationSignal? {
        cancel()
        return if (file.incoming == null) null else CancellationSignal().also { current = it }
    }
    fun cancel() {
        val signal = current ?: return
        current = null
        // Canceling may call into an unresponsive provider. Never do that on the UI thread.
        signal.cancelProvider()
    }
}

internal fun InputStream.previewPrefix(limit: Int, valid: () -> Boolean): ByteArray {
    require(limit > 0)
    val data = ByteArray(limit)
    var count = 0
    while (count < limit) {
        if (!valid()) throw Stopped()
        val n = read(data, count, minOf(64 * KIB, limit - count))
        if (n < 0) break
        if (n == 0) throw LocalFailure(msg(R.string.file_short_read))
        count += n
    }
    if (!valid()) throw Stopped()
    return if (count == limit) data else data.copyOf(count)
}

/** Network previews bypass our own file provider. An incoming provider may not know its length. */
internal fun ViewerFile.prefix(app: Context, limit: Int, valid: () -> Boolean) = prefix(app, limit, valid, null)

internal fun ViewerFile.prefix(app: Context, limit: Int, valid: () -> Boolean, signal: CancellationSignal?): ByteArray {
    if (!valid()) throw Stopped()
    if (incoming != null) return readIncoming(app, signal, valid) { input ->
        input.previewPrefix(limit, valid).also { capture?.remember(it, limit, app.cacheDir) }
    }
    require(item.size >= 0 && limit > 0) { msg(R.string.preview_unknown_size) }
    val count = minOf(item.size, limit.toLong()).toInt()
    val data = ByteArray(count)
    local?.let { source ->
        val file = LocalFiles(app.volumes()).checked(source, false)
        item.checkLocal(file)
        file.inputStream().use { stream ->
            var start = 0
            while (start < count) {
                if (!valid()) throw Stopped()
                val n = stream.read(data, start, count - start)
                if (n <= 0) throw LocalFailure(msg(R.string.local_file_changed))
                start += n
            }
        }
        item.checkLocal(file)
        return data
    }
    val id = requireNotNull(profile)
    val target = requireNotNull(remote)
    Connections(app).login(id).use { login ->
        if (!valid() || login.server != target.server) throw Stopped()
        Network.open(login, target).use { reader ->
            val stamp = reader.stamp()
            if (stamp.size != item.size) throw RemoteProblem(msg(R.string.file_changed_retry))
            var start = 0
            while (start < count) {
                if (!valid()) throw Stopped()
                val want = minOf(count - start, reader.maxRead, 512 * KIB)
                val n = reader.read(start.toLong(), data, start, want)
                if (n !in 1..want) throw RemoteProblem(msg(R.string.file_short_read))
                start += n
            }
            if (!valid()) throw Stopped()
            if (stamp != reader.stamp()) throw RemoteProblem(msg(R.string.file_changed_retry))
        }
    }
    return data
}

/** A random-access snapshot for readers. Remote and incoming data stay in the private cache only. */
internal class PreparedDocument @JvmOverloads constructor(
    val path: File, private val original: Item?, private val temporary: Boolean = original == null,
    val remoteDigest: String? = null
) : java.io.Closeable {
    fun check() { original?.checkLocal(path) }
    override fun close() { if (temporary) path.delete() }
}

private fun InputStream.cacheIncoming(file: File, limit: Long, expected: Long, valid: () -> Boolean,
                                      progress: (Long) -> Unit) {
    val cache = requireNotNull(file.parentFile)
    val buffer = ByteArray(64 * KIB)
    var count = 0L
    var reported = -MIB.toLong()
    var space = 0L
    file.outputStream().use { output ->
        while (true) {
            if (!valid()) throw Stopped()
            // Read one byte past the cap, even if the provider advertised a smaller size.
            val n = read(buffer, 0, minOf(buffer.size.toLong(), limit - count + 1).toInt())
            if (n < 0) break
            if (n == 0) throw LocalFailure(msg(R.string.file_short_read))
            if (expected >= 0 && count + n > expected) throw LocalFailure(msg(R.string.length_changed))
            if (count + n > limit) throw LocalFailure(msg(R.string.document_too_large))
            // Reserve room for the system and recheck while other transfers may be writing.
            if (space < n) space = minOf(MIB.toLong(), ArchiveNames.space(cache))
            if (space < n) throw LocalFailure(msg(R.string.low_space))
            if (!valid()) throw Stopped()
            try { output.write(buffer, 0, n) }
            catch (e: IOException) { throw LocalFailure(msg(R.string.temp_create_failed), e) }
            count += n
            space -= n
            if (count - reported >= MIB) {
                reported = count
                progress(count)
            }
        }
    }
    if (count < expected) throw LocalFailure(msg(R.string.file_short_read))
    if (reported != count) progress(count)
}

internal fun ViewerFile.prepareDocument(
    app: Context, kind: String, limitMiB: Int, valid: () -> Boolean,
    signal: CancellationSignal? = null, progress: (Long) -> Unit = {}
): PreparedDocument {
    if (!valid()) throw Stopped()
    local?.let { source ->
        val file = LocalFiles(app.volumes()).checked(source, false)
        item.checkLocal(file)
        return PreparedDocument(file, item)
    }
    val limit = limitMiB.toLong() * MIB
    if (incoming != null) {
        capture?.file()?.let { return PreparedDocument(it, null, temporary = false) }
        if (item.size > limit) throw LocalFailure(msg(R.string.document_too_large))
        if (item.size > ArchiveNames.space(app.cacheDir)) throw LocalFailure(msg(R.string.low_space))
    } else {
        require(item.size in 0..limit && item.size <= ArchiveNames.space(app.cacheDir)) {
            msg(R.string.remote_preview_limit, kind, limitMiB)
        }
    }
    val file = try { File.createTempFile("document-", ".tmp", app.cacheDir) }
        catch (e: IOException) { throw LocalFailure(msg(R.string.temp_create_failed), e) }
    try {
        if (incoming != null) {
            readIncoming(app, signal, valid) { it.cacheIncoming(file, limit, item.size, valid, progress) }
            if (!valid()) throw Stopped()
            capture?.keep(file)
            return PreparedDocument(file, null, temporary = capture == null)
        }
        val target = requireNotNull(remote)
        val proof = Connections(app).login(requireNotNull(profile)).use { login ->
            if (!valid() || login.server != target.server) throw Stopped()
            Network.open(login, target).use { reader ->
                file.outputStream().use { output ->
                    var count = 0L
                    var reported = -MIB.toLong()
                    reader.digest(item.size, Control(), output) { n ->
                        if (!valid()) throw Stopped()
                        count += n
                        if (count - reported >= MIB || count == item.size) {
                            reported = count
                            progress(count)
                        }
                    }
                }
            }
        }
        if (!valid()) throw Stopped()
        return PreparedDocument(file, null, remoteDigest = proof.sha)
    } catch (error: Throwable) {
        file.delete()
        throw error
    }
}

internal fun <T> ViewerFile.documentFile(app: Context, valid: () -> Boolean, signal: CancellationSignal? = null,
                                        action: (File) -> T): T =
    prepareDocument(app, "Office", 32, valid, signal).use { copy ->
        action(copy.path).also { copy.check() }
    }

internal fun ViewerFile.readStatus(kind: String, done: Long = 0): String {
    if (remote == null && incoming == null) return msg(R.string.opening_kind, kind)
    val progress = msg(R.string.reading_temporary, formatSize(done))
    return if (item.size > 0) progress + " / " + formatSize(item.size) else progress
}
