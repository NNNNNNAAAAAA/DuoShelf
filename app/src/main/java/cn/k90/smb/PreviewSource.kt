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

internal fun <T> ViewerFile.documentFile(app: Context, valid: () -> Boolean, action: (File) -> T): T {
    if (!valid()) throw Stopped()
    local?.let { source ->
        val file = LocalFiles(app.volumes()).checked(source, false)
        item.checkLocal(file)
        val result = action(file)
        item.checkLocal(file)
        return result
    }
    require(item.size in 0..32L * MIB && item.size <= ArchiveNames.space(app.cacheDir)) {
        "远程 Office 预览限 32 MiB 且需要可用缓存空间，可用其他应用打开"
    }
    val file = File.createTempFile("document-", ".tmp", app.cacheDir)
    try {
        val target = requireNotNull(remote)
        Connections(app).login(requireNotNull(profile)).use { login ->
            if (!valid() || login.server != target.server) throw Stopped()
            Network.open(login, target).use { reader ->
                file.outputStream().use { output ->
                    reader.digest(item.size, Control(), output) { if (!valid()) throw Stopped() }
                }
            }
        }
        return action(file)
    } finally {
        file.delete()
    }
}
