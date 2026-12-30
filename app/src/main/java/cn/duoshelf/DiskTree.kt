package cn.duoshelf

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
        val entries = dir.listFiles() ?: throw LocalFailure(msg(R.string.cannot_read_local_folder))
        return entries.map { f ->
            Item(f.name, f.isDirectory, if (f.isDirectory) 0 else f.length(), f.lastModified(),
                Files.isSymbolicLink(f.toPath()) || !f.isFile && !f.isDirectory)
        }
    }

    override fun reader(path: String): Reader {
        val src = file(path)
        if (!Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS)) throw LocalFailure(msg(R.string.regular_files_only))
        return object : Reader {
            private val input = RandomAccessFile(src, "r")
            override val maxRead = 512 * KIB
            override fun stamp(): Stamp {
                val a = Files.readAttributes(file(path).toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!a.isRegularFile || input.length() != a.size()) throw LocalFailure(msg(R.string.local_source_changed))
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
        if (!file(path).mkdir()) throw LocalFailure(msg(R.string.create_folder_failed))
    }

    override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
        val dest = file(path)
        val space = dest.parentFile!!.usableSpace
        if (space > 0 && space < length) throw LocalFailure(msg(R.string.destination_full))
        Files.newOutputStream(dest.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use {
            created()
            content(it)
        }
        java.nio.channels.FileChannel.open(dest.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
    }

    override fun rename(path: String, to: String, directory: Boolean) {
        val dst = file(to).toPath()
        if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) throw LocalFailure(msg(R.string.no_overwrite))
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
            if (directory != src.isDirectory) throw LocalFailure(msg(R.string.type_changed))
            Files.delete(src.toPath())
        }
    }
}
