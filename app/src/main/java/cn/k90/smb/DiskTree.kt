package cn.k90.smb

import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

internal val File.portablePath get() = absolutePath.replace(File.separatorChar, '/').trimEnd('/')

internal class DiskTree(private val fs: LocalFiles) : TransferTree {
    override val scope = "local"
    private fun file(path: String, root: Boolean = false) =
        fs.checked(File(path.ifEmpty { "/" }), allowRoot = root)

    override fun children(folder: String): List<Item> {
        val dir = file(folder, true)
        val entries = dir.listFiles() ?: throw LocalFailure("无法读取本机目录，请检查权限")
        return entries.map { f ->
            Item(f.name, f.isDirectory, if (f.isDirectory) 0 else f.length(), f.lastModified(),
                Files.isSymbolicLink(f.toPath()) || !f.isFile && !f.isDirectory)
        }
    }

    override fun reader(path: String): Reader {
        val src = file(path)
        if (!Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS)) throw LocalFailure("仅支持普通文件")
        return object : Reader {
            private val input = RandomAccessFile(src, "r")
            override val maxRead = 512 * KIB
            override fun stamp(): Stamp {
                val a = Files.readAttributes(file(path).toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!a.isRegularFile || input.length() != a.size()) throw LocalFailure("本机源文件已变化")
                return Stamp(a.size(), a.lastModifiedTime().toMillis(), 0, a.creationTime().toMillis(), 0,
                    a.fileKey()?.toString().orEmpty())
            }
            override fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int {
                if (input.filePointer != at) input.seek(at)
                return input.read(buffer, start, length)
            }
            override fun close() = input.close()
        }
    }

    override fun mkdir(path: String) {
        if (!file(path).mkdir()) throw LocalFailure("无法创建文件夹，请检查权限和同名项目")
    }

    override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
        val dest = file(path)
        val space = dest.parentFile!!.usableSpace
        if (space > 0 && space < length) throw LocalFailure("目标空间不足")
        Files.newOutputStream(dest.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use {
            created()
            content(it)
        }
        java.nio.channels.FileChannel.open(dest.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
    }

    override fun rename(path: String, to: String, directory: Boolean) {
        val dst = file(to).toPath()
        if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) throw LocalFailure("目标已存在，未覆盖")
        Files.move(file(path).toPath(), dst)
    }

    override fun remove(path: String, directory: Boolean, expected: Proof?, control: Control) {
        val src = file(path)
        if (expected != null) {
            require(!directory)
            reader(path).use { it.confirmOriginal(expected, control) }
            control.check()
            fs.trash(src)
        } else {
            // Files.delete fails for a non-empty directory, even if another writer races this step.
            if (directory != src.isDirectory) throw LocalFailure("文件类型已变化")
            Files.delete(src.toPath())
        }
    }
}
