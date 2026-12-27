package cn.k90.smb

import android.content.Context
import java.io.File

/** In-app previews run directly on workers. No proxy descriptor or content provider is involved. */
internal fun ViewerFile.prefix(app: Context, limit: Int, valid: () -> Boolean): ByteArray {
    if (!valid()) throw Stopped()
    require(item.size >= 0 && limit > 0) { "无法确定文件长度，请用其他应用打开" }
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
                if (n <= 0) throw LocalFailure("本机文件已变化")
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
            if (stamp.size != item.size) throw RemoteProblem("文件已变化，请刷新后重试")
            var start = 0
            while (start < count) {
                if (!valid()) throw Stopped()
                val want = minOf(count - start, reader.maxRead, 512 * KIB)
                val n = reader.read(start.toLong(), data, start, want)
                if (n !in 1..want) throw RemoteProblem("文件读取不完整")
                start += n
            }
            if (!valid()) throw Stopped()
            if (stamp != reader.stamp()) throw RemoteProblem("文件已变化，请刷新后重试")
        }
    }
    return data
}

/** A random-access snapshot for readers. Remote data stays in the private cache only. */
internal class PreparedDocument(val path: File, private val original: Item?) : java.io.Closeable {
    fun check() { original?.checkLocal(path) }
    override fun close() { if (original == null) path.delete() }
}

internal fun ViewerFile.prepareDocument(
    app: Context, kind: String, limitMiB: Int, valid: () -> Boolean,
    progress: (Long) -> Unit = {}
): PreparedDocument {
    if (!valid()) throw Stopped()
    local?.let { source ->
        val file = LocalFiles(app.volumes()).checked(source, false)
        item.checkLocal(file)
        return PreparedDocument(file, item)
    }
    require(item.size in 0..limitMiB.toLong() * MIB && item.size <= ArchiveNames.space(app.cacheDir)) {
        "远程 $kind 预览限 $limitMiB MiB 且需要可用缓存空间，可用其他应用打开"
    }
    val file = File.createTempFile("document-", ".tmp", app.cacheDir)
    try {
        val target = requireNotNull(remote)
        Connections(app).login(requireNotNull(profile)).use { login ->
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
        return PreparedDocument(file, null)
    } catch (error: Throwable) {
        file.delete()
        throw error
    }
}

internal fun <T> ViewerFile.documentFile(app: Context, valid: () -> Boolean, action: (File) -> T): T =
    prepareDocument(app, "Office", 32, valid).use { copy ->
        action(copy.path).also { copy.check() }
    }

internal fun ViewerFile.readStatus(kind: String, done: Long = 0) =
    if (remote == null) "正在打开 $kind…" else "正在临时读取 " + formatSize(done) + " / " + formatSize(item.size)
