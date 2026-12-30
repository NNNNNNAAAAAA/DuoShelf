package cn.duoshelf

import be.stef.rar.RarArchive
import net.lingala.zip4j.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.zip.GZIPInputStream

/** No extractAll: library-supplied names are validated and are never absolute output paths. */
internal class ArchiveReader(
    private val source: File,
    private val format: ArchiveFormat,
    private val password: CharArray,
    private val legacyChinese: Boolean,
    private val control: Control,
    private val meter: Meter? = null
) {
    private val buffer = ByteArray(128 * KIB)
    private var written = 0L
    private var nextSpaceCheck = 0L
    private val limit = ArchiveNames.limit(source)

    fun read(directory: File? = null): ArchiveListing {
        val root = directory?.canonicalFile
        val names = ArchiveNames(if (root == null) limit else minOf(limit, ArchiveNames.space(root)))
        val preview = ArrayList<String>()
        var locked = false
        fun register(name: String, folder: Boolean, size: Long): String {
            control.check()
            val path = names.add(name, folder, size)
            if (preview.size < 300) preview.add(path + if (folder) "/" else "")
            return path
        }
        fun start(total: Long) {
            meter?.begin(Progress(Phase.COPYING, total, plan = Plan(1),
                info = format.label + if (total > 0) " · " + msg(R.string.writing_locally) else " · " + msg(R.string.extract_sequential)))
        }
        when (format) {
            ArchiveFormat.RAR -> {
                Files.newByteChannel(source.toPath(), StandardOpenOption.READ).use { channel ->
                    val input = RarChannel(channel, control)
                    val archive = try {
                        RarArchive.open(input, if (password.isEmpty()) null else String(password))
                    } catch (e: IOException) {
                        if (e.message?.contains("multi-volume", true) == true)
                            throw LocalFailure(msg(R.string.rar_multiple), e)
                        throw e
                    }
                    require(!archive.areHeadersLocked()) { msg(R.string.encrypted_names) }
                    input.indexing = false
                    archive.maxDictionarySize = minOf(48L * MIB, Runtime.getRuntime().maxMemory() / 4)
                    val paths = archive.entries.map { entry ->
                        if (entry.isEncrypted) locked = true
                        register(entry.name, entry.isDirectory, entry.unpackedSize)
                    }
                    if (root != null) {
                        require(!locked || password.isNotEmpty()) { msg(R.string.archive_needs_password) }
                        start(names.total)
                        for ((i, entry) in archive.entries.withIndex()) {
                            control.check()
                            if (entry.isDirectory) ensureDirectory(root, paths[i])
                            else writeEntry(root, paths[i], entry.unpackedSize) { sink ->
                                // The library receives a bounded byte sink, never a destination path.
                                val out = sink.buffered(64 * KIB)
                                archive.extract(entry, out)
                                out.flush()
                            }
                        }
                    }
                }
            }
            ArchiveFormat.ZIP -> {
                val count = checkZipDirectory(source)
                openZip().use { zip ->
                    val headers = zip.fileHeaders
                    require(!zip.isSplitArchive && count == headers.size) { msg(R.string.zip_multiple) }
                    val paths = headers.map { header ->
                        val attr = header.externalFileAttributes
                        if (attr != null && attr.size >= 4) {
                            checkAttributes((attr[3].toInt() shl 24) or ((attr[1].toInt() and 255) shl 8))
                        }
                        if (header.isEncrypted) locked = true
                        register(header.fileName, header.isDirectory, header.uncompressedSize)
                    }
                    if (root != null) {
                        require(!locked || password.isNotEmpty()) { msg(R.string.archive_needs_password) }
                        start(names.total)
                        for ((i, h) in headers.withIndex()) {
                            control.check()
                            if (h.isDirectory) ensureDirectory(root, paths[i])
                            else zip.getInputStream(h).use { data ->
                                save(root, paths[i], h.uncompressedSize) { data.read(buffer) }
                            }
                        }
                    }
                }
            }
            ArchiveFormat.SEVEN -> {
                val builder = SevenZFile.builder().setFile(source).setMaxMemoryLimitKiB(48 * KIB)
                if (password.isNotEmpty()) builder.setPassword(password)
                builder.get().use { seven ->
                    val paths = seven.entries.map { entry ->
                        require(!entry.isAntiItem && !(entry.isDirectory && entry.hasStream())) { msg(R.string.unsupported_seven_entry) }
                        if (entry.hasWindowsAttributes) checkAttributes(entry.windowsAttributes)
                        register(entry.name ?: throw LocalFailure(msg(R.string.seven_missing_name)), entry.isDirectory, entry.size)
                    }
                    if (root != null) {
                        start(names.total)
                        for (path in paths) {
                            control.check()
                            val entry = seven.nextEntry ?: throw LocalFailure(msg(R.string.seven_incomplete))
                            if (entry.isDirectory) ensureDirectory(root, path)
                            else save(root, path, entry.size) { seven.read(buffer) }
                        }
                    }
                }
            }
            ArchiveFormat.TAR, ArchiveFormat.TAR_GZ -> {
                if (root != null) start(0)
                source.inputStream().buffered(128 * KIB).use { compressed ->
                    val decoded = if (format == ArchiveFormat.TAR_GZ) GZIPInputStream(compressed, 64 * KIB) else compressed
                    val bounded = TarInput(decoded, control, limit + 32L * MIB)
                    TarArchiveInputStream(bounded, "UTF-8").use { tar ->
                        while (true) {
                            control.check()
                            val entry = tar.nextEntry ?: break
                            require(entry.isCheckSumOK && !entry.isSparse && !entry.isSymbolicLink && !entry.isLink &&
                                (entry.isDirectory || entry.isFile) && tar.canReadEntryData(entry)) { msg(R.string.tar_header) }
                            // The common tar -czf x.tar.gz . spelling produces a harmless ./ root.
                            val relative = entry.name.removePrefix("./")
                            if (entry.isDirectory && entry.size == 0L && entry.name in listOf(".", "./")) continue
                            val path = register(relative, entry.isDirectory, entry.size)
                            if (entry.isDirectory) {
                                if (root != null) ensureDirectory(root, path)
                            } else if (root != null) {
                                save(root, path, entry.size) { tar.read(buffer) }
                            } else {
                                while (tar.read(buffer) != -1) control.check()
                            }
                        }
                        // Pull through gzip's trailer to verify its CRC, even after TAR's zero blocks.
                        while (true) {
                            val n = bounded.read(buffer)
                            if (n == -1) break
                            require((0 until n).all { buffer[it] == 0.toByte() }) { msg(R.string.tar_trailing) }
                        }
                        require(names.count > 0 || bounded.bytes >= 1024) { msg(R.string.tar_incomplete) }
                    }
                }
            }
        }
        control.check()
        if (root != null) require(written == names.total) { msg(R.string.extract_length) }
        return ArchiveListing(names.count, names.total, preview, locked)
    }

    private fun openZip(): ZipFile {
        fun open(charset: Charset) = ZipFile(source, password).apply { this.charset = charset }
        if (!legacyChinese) {
            val file = open(Charsets.UTF_8)
            try {
                // Older Chinese Windows compressors often omit ZIP's UTF-8 flag.
                if (file.fileHeaders.none { '\uFFFD' in it.fileName && !it.isFileNameUTF8Encoded }) return file
            } catch (e: Throwable) {
                file.close()
                throw e
            }
            file.close()
        }
        return open(Charset.forName("GB18030"))
    }

    private fun checkAttributes(attributes: Int) {
        val mode = attributes ushr 28
        require(attributes and 0x400 == 0 && (mode == 0 || mode == 4 || mode == 8)) {
            msg(R.string.archive_links)
        }
    }

    private fun ensureDirectory(root: File, path: String): File {
        var current = root
        if (path.isNotEmpty()) for (part in path.split('/')) {
            val child = File(current, part)
            if (!Files.isDirectory(child.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(child.toPath())
            require(child.canonicalFile == child && !Files.isSymbolicLink(child.toPath())) { msg(R.string.extract_folder_changed) }
            current = child
        }
        return current
    }

    private fun save(root: File, path: String, size: Long, next: () -> Int) {
        writeEntry(root, path, size) { out ->
            while (true) {
                control.check()
                val count = next()
                if (count == -1) break
                require(count > 0) { msg(R.string.extract_interrupted) }
                out.write(buffer, 0, count)
            }
        }
    }

    private fun writeEntry(root: File, path: String, size: Long, write: (OutputStream) -> Unit) {
        val parent = ensureDirectory(root, path.parentPath())
        val file = File(parent, path.leaf())
        require(parent.canonicalFile == parent && file.canonicalFile == file) { msg(R.string.extract_path_changed) }
        var actual = 0L
        Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
            write(object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    control.check()
                    require(len in 0..(size - actual)) { msg(R.string.extract_oversized) }
                    if (written >= nextSpaceCheck) {
                        require(ArchiveNames.space(root) >= len) { msg(R.string.low_space) }
                        nextSpaceCheck = written + 4L * MIB
                    }
                    out.write(b, off, len)
                    actual += len
                    written += len
                    meter?.add(len)
                }
            })
        }
        require(actual == size) { msg(R.string.compressed_eof) }
    }
}

private class RarChannel(private val source: SeekableByteChannel, private val control: Control) :
    SeekableByteChannel by source {
    var indexing = true
    private var bytes = 0L
    override fun read(dst: ByteBuffer): Int {
        control.check()
        val n = source.read(dst)
        if (indexing && n > 0) {
            bytes += n
            require(bytes <= 16L * MIB) { msg(R.string.rar_index_limit) }
        }
        return n
    }
    override fun position(newPosition: Long): SeekableByteChannel {
        source.position(newPosition)
        return this
    }
}

private class TarInput(input: InputStream, private val control: Control, private val limit: Long) : FilterInputStream(input) {
    var bytes = 0L
        private set
    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        control.check()
        val n = super.read(b, off, len)
        if (n > 0) {
            bytes += n
            require(bytes <= limit) { msg(R.string.tar_limit) }
        }
        return n
    }
    override fun skip(n: Long): Long = 0L
}
