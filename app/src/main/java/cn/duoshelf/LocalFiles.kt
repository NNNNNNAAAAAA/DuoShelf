package cn.duoshelf

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID

data class Volume(val name: String, val root: File)
data class Trashed(val entry: File, val original: File, val date: Long)

/** All operations stay below one of the selected storage roots. Don't follow symlinks. */
class LocalFiles(volumes: List<Volume>) {
    val volumes = volumes.map { it.copy(root = it.root.canonicalFile) }
    companion object {
        const val TRASH = ".DuoShelf-Recycle"
        val temporary = Regex("(?:duoshelf|k90)-[a-f0-9-]{36}\\.part")
        fun name(value: String): String {
            require(validName(value) && value.isNotBlank() && value != TRASH &&
                value.toByteArray().size <= 255 && value.none { it in "*?\"<>|" }) { msg(R.string.invalid_name) }
            return value
        }
        fun unique(directory: File, name: String): File {
            val value = name(name)
            val split = if (value.length > 7 && value.endsWith(".tar.gz", true)) value.length - 7
                else value.lastIndexOf('.').takeIf { it > 0 } ?: value.length
            var candidate = File(directory, value)
            var counter = 1
            while (Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (counter > 10_000) throw LocalFailure(msg(R.string.many_duplicates))
                candidate = File(directory, value.take(split) + " (" + (counter++) + ")" + value.drop(split))
            }
            return candidate
        }
    }

    private fun within(file: File, directory: File) = file.toPath().startsWith(directory.toPath())
    fun volume(file: File): Volume = volumes.firstOrNull { within(file, it.root) }
        ?: throw LocalFailure(msg(R.string.path_not_managed))

    fun checked(file: File, allowRoot: Boolean = true, trash: Boolean = false): File {
        val normalized = file.absoluteFile.toPath().normalize().toFile()
        val root = volume(normalized).root
        if ((!allowRoot && normalized == root) || file.absoluteFile != normalized || normalized.canonicalFile != normalized ||
            Files.isSymbolicLink(normalized.toPath())) throw LocalFailure(msg(R.string.unsafe_storage_path))
        if (within(normalized, File(root, "Android/data")) || within(normalized, File(root, "Android/obb")) ||
            (!trash && within(normalized, File(root, TRASH)))) throw LocalFailure(msg(R.string.protected_folder))
        return normalized
    }

    fun list(directory: File, hidden: Boolean): List<File> {
        val dir = checked(directory)
        val items = dir.listFiles() ?: throw LocalFailure(msg(R.string.folder_read_denied))
        val root = volume(dir).root
        return items.filter { f ->
            (hidden || !f.name.startsWith('.')) && f.name != TRASH &&
                !temporary.matches(f.name) && !f.name.startsWith(".duoshelf-stage-") &&
                !Files.isSymbolicLink(f.toPath()) &&
                f != File(root, "Android/data") && f != File(root, "Android/obb")
        }
    }

    fun mkdir(directory: File, input: String): File {
        val f = File(checked(directory), name(input))
        if (!f.mkdir()) throw LocalFailure(msg(R.string.new_folder_conflict))
        return f
    }

    fun rename(file: File, input: String): File {
        val source = checked(file, false)
        val to = File(source.parentFile, name(input))
        if (source != to) moveExact(source, to)
        return to
    }

    private fun moveExact(source: File, dest: File) {
        if (Files.exists(dest.toPath(), LinkOption.NOFOLLOW_LINKS)) throw LocalFailure(msg(R.string.no_overwrite))
        try {
            Files.move(source.toPath(), dest.toPath())
        } catch (e: IOException) { throw LocalFailure(msg(R.string.move_denied), e) }
    }

    fun paste(sources: List<File>, folder: File, move: Boolean,
              progress: (String, Long) -> Unit = { _, _ -> }): List<File> {
        val dir = checked(folder)
        val validated = sources.distinct().map { checked(it, false) }
        require(validated.isNotEmpty() && dir.isDirectory)
        for (src in validated) {
            if (within(dir, src)) throw LocalFailure(msg(R.string.folder_inside_itself))
            if (!src.exists()) throw LocalFailure(msg(R.string.source_gone))
            if (move && volume(src) != volume(dir)) throw LocalFailure(msg(R.string.move_across_volumes))
        }
        return validated.map { src ->
            if (move && src.parentFile == dir) return@map src
            val dest = unique(dir, src.name)
            if (move) moveExact(src, dest) else copyOne(src, dest, progress)
            dest
        }
    }

    private fun copyOne(src: File, dest: File, progress: (String, Long) -> Unit) {
        checked(src, false)
        checked(dest, false)
        if (src.isDirectory) {
            if (!dest.mkdir()) throw LocalFailure(msg(R.string.create_destination_failed))
            val entries = src.listFiles() ?: throw LocalFailure(msg(R.string.unreadable_subfolders))
            for (file in entries) {
                if (file.name == TRASH || temporary.matches(file.name)) continue
                copyOne(file, File(dest, file.name), progress)
            }
        } else {
            if (!src.isFile) throw LocalFailure(msg(R.string.regular_files_only))
            val tmp = File(dest.parentFile, "duoshelf-" + UUID.randomUUID() + ".part")
            val length = src.length()
            val modified = src.lastModified()
            val stream = Files.newOutputStream(tmp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            try {
                stream.use { out ->
                    src.inputStream().use { input ->
                        val buf = ByteArray(256 * KIB)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            progress(src.name, n.toLong())
                        }
                    }
                }
                if (length != tmp.length() || src.length() != length || src.lastModified() != modified)
                    throw LocalFailure(msg(R.string.source_changed_kept))
                moveExact(tmp, dest)
            } finally { Files.deleteIfExists(tmp.toPath()) }
        }
        dest.setLastModified(src.lastModified())
    }

    fun trash(file: File): Trashed {
        val src = checked(file, false)
        val root = volume(src).root
        val bin = checked(File(root, TRASH), trash = true)
        if (!bin.isDirectory && !bin.mkdir()) throw LocalFailure(msg(R.string.create_trash_failed))
        val ticket = File(bin, UUID.randomUUID().toString())
        if (!ticket.mkdir()) throw LocalFailure(msg(R.string.trash_record_failed))
        val info = File(ticket, "original")
        try {
            info.writeText(src.relativeTo(root).path)
            val item = File(ticket, "item")
            moveExact(src, item)
            return Trashed(item, src, info.lastModified())
        } catch (e: Throwable) {
            info.delete()
            ticket.delete()
            throw e
        }
    }

    fun recycled(): List<Trashed> = volumes.flatMap { volume ->
        val bin = checked(File(volume.root, TRASH), trash = true)
        bin.listFiles().orEmpty().mapNotNull { dir ->
            runCatching {
                val meta = checked(File(dir, "original"), trash = true)
                val entry = checked(File(dir, "item"), trash = true)
                require(meta.isFile && meta.length() in 1..16384 && entry.exists())
                val original = checked(File(volume.root, meta.readText()), false)
                Trashed(entry, original, meta.lastModified())
            }.getOrNull()
        }
    }.sortedByDescending { it.date }

    fun restore(item: Trashed): File {
        val original = checked(item.original, false)
        val parent = original.parentFile!!
        if (!parent.isDirectory && !parent.mkdirs()) throw LocalFailure(msg(R.string.restore_folder_failed))
        val dest = unique(parent, original.name)
        moveExact(trashItem(item), dest)
        clearTicket(item)
        return dest
    }
    private fun trashItem(item: Trashed): File {
        val f = checked(item.entry, false, true)
        require(f.name == "item" && f.parentFile!!.parentFile == File(volume(f).root, TRASH))
        return f
    }

    fun erase(item: Trashed) {
        fun remove(f: File) {
            checked(f, false, true)
            if (f.isDirectory) {
                val entries = f.listFiles() ?: throw LocalFailure(msg(R.string.empty_folder_failed))
                entries.forEach(::remove)
            }
            Files.delete(f.toPath())
        }
        remove(trashItem(item))
        clearTicket(item)
    }

    private fun clearTicket(item: Trashed) {
        val dir = item.entry.parentFile!!
        File(dir, "original").delete()
        dir.delete()
    }
}
