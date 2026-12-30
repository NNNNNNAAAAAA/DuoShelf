package cn.duoshelf

import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.tukaani.xz.LZMA2Options
import java.io.File
import java.io.OutputStream
import java.nio.file.attribute.FileTime
import java.util.zip.GZIPOutputStream

/** Names and sizes are checked before the writer starts. The source interface is read-only here. */
internal class ArchiveWriter(private val control: Control, private val meter: Meter) {
    private data class Member(val pick: Picked, val path: String)
    private val members = ArrayList<Member>()
    private val index = ArchiveNames()

    private fun scan(tree: TransferTree, pick: Picked, path: String) {
        control.check()
        val item = pick.item
        require(!item.unsafe) { msg(R.string.cannot_compress_links) }
        val safe = index.add(path, item.folder, if (item.folder) 0 else item.size)
        members.add(Member(pick, safe))
        if (item.folder) {
            for (child in tree.children(pick.path)) {
                scan(tree, Picked(joinPath(pick.path, child.name), child), joinPath(safe, child.name))
            }
        }
    }

    fun write(tree: TransferTree, items: List<Picked>, file: File, format: ArchiveFormat, password: CharArray) {
        require(items.isNotEmpty() && (format.password || password.isEmpty())) { msg(R.string.password_unsupported) }
        items.forEach { scan(tree, it, it.item.name) }
        val plan = Plan(1)
        meter.begin(Progress(Phase.COPYING, index.total, plan = plan,
            info = format.label + " · " + msg(R.string.item_count, index.count)))
        fun content(member: Member, stream: OutputStream) {
            control.check()
            val (path, item) = member.pick
            if (item.folder) return
            tree.reader(path).use { it.digest(item.size, control, stream, meter::add) }
        }
        when (format) {
            ArchiveFormat.RAR -> throw LocalFailure(msg(R.string.rar_read_only))
            ArchiveFormat.ZIP -> file.outputStream().buffered(128 * KIB).use { sink ->
                ZipOutputStream(sink, password, Charsets.UTF_8).use { zip ->
                    for (member in members) {
                        control.check()
                        val item = member.pick.item
                        zip.putNextEntry(ZipParameters().apply {
                            fileNameInZip = member.path + if (item.folder) "/" else ""
                            entrySize = if (item.folder) 0 else item.size
                            if (item.modified > 0) lastModifiedFileTime = item.modified
                            if (!item.folder && password.isNotEmpty()) {
                                isEncryptFiles = true
                                encryptionMethod = EncryptionMethod.AES
                                aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                            }
                        })
                        content(member, zip)
                        zip.closeEntry()
                    }
                }
            }
            ArchiveFormat.SEVEN -> SevenZOutputFile(file, password.takeIf { it.isNotEmpty() }).use { seven ->
                // Keep the encoder's dictionary small even on memory-constrained TV boxes.
                seven.setContentMethods(listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(1))))
                val sink = object : OutputStream() {
                    override fun write(b: Int) = seven.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) = seven.write(b, off, len)
                }
                for (member in members) {
                    control.check()
                    val item = member.pick.item
                    seven.putArchiveEntry(SevenZArchiveEntry().apply {
                        name = member.path
                        isDirectory = item.folder
                        if (item.modified > 0) lastModifiedTime = FileTime.fromMillis(item.modified)
                    })
                    content(member, sink)
                    seven.closeArchiveEntry()
                }
            }
            ArchiveFormat.TAR, ArchiveFormat.TAR_GZ -> file.outputStream().buffered(128 * KIB).use { out ->
                val data = if (format == ArchiveFormat.TAR_GZ) GZIPOutputStream(out, 64 * KIB) else out
                TarArchiveOutputStream(data, "UTF-8").use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                    tar.setAddPaxHeadersForNonAsciiNames(true)
                    for (member in members) {
                        control.check()
                        val item = member.pick.item
                        tar.putArchiveEntry(TarArchiveEntry(member.path + if (item.folder) "/" else "").apply {
                            size = if (item.folder) 0 else item.size
                            if (item.modified > 0) lastModifiedTime = FileTime.fromMillis(item.modified)
                        })
                        content(member, tar)
                        tar.closeArchiveEntry()
                    }
                }
            }
        }
        control.check()
        // Another device can add or replace a file after its directory has been scanned.
        // Re-list metadata only, without transferring the file contents a second time.
        meter.begin(meter.view().copy(phase = Phase.SCANNING, rate = 0.0, info = msg(R.string.checking_source)))
        tree.validatePicks(members.map { it.pick }, emptySet(), control, completeSnapshot = true)
    }
}
