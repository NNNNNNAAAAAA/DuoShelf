package cn.duoshelf

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.share.DiskEntry
import com.hierynomus.smbj.share.File as SmbFile
import java.io.OutputStream
import java.util.EnumSet

/** One session per side. FILE_CREATE and replaceIfExists=false are enforced on the server. */
internal class SmbTree(login: Login, share: String) : DeleteTree {
    override val scope = login.server.scope(share)
    private val link = Link.open(login)
    override val deleteIdentity get() = scope + "|" + link.serverId
    private val disk = try { link.disk(share) } catch (e: Throwable) { link.close(); throw e }
    private val readOnly = EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ)
    private val noLinks = EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)

    private fun smb(path: String): String {
        val parts = path.removePrefix("/").split('/')
        require(path.isEmpty() || parts.all { validName(it) && it.none { c -> c in "*?\"<>|" } &&
            !it.endsWith(' ') && !it.endsWith('.') }) { msg(R.string.smb_invalid_path) }
        return parts.joinToString("\\")
    }

    override fun children(folder: String): List<Item> =
        disk.list(smb(folder), FileIdBothDirectoryInformation::class.java, null,
            EnumSet.of(AccessMask.FILE_LIST_DIRECTORY, AccessMask.FILE_READ_ATTRIBUTES))
            .filter { it.fileName != "." && it.fileName != ".." }.map { it.toItem() }

    private fun open(path: String, directory: Boolean, deleting: Boolean, reviewed: Item? = null): DiskEntry {
        require(path.isNotEmpty())
        val access = EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES)
        if (!directory && reviewed == null) access.add(AccessMask.FILE_READ_DATA)
        if (deleting) access.add(AccessMask.DELETE)
        val entry = if (directory)
            disk.openDirectory(smb(path), access, null, readOnly, SMB2CreateDisposition.FILE_OPEN, noLinks)
        else disk.openFile(smb(path), access, null, readOnly, SMB2CreateDisposition.FILE_OPEN, noLinks)
        try {
            val info = entry.fileInformation
            if (info.standardInformation.isDirectory != directory ||
                info.basicInformation.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L)
                throw RemoteProblem(msg(R.string.smb_link_changed))
            // Compare the opened object itself, denying writes and replacement until close.
            if (reviewed != null) {
                val basic = info.basicInformation
                val id = info.internalInformation.indexNumber
                if (reviewed.fileId != 0L && reviewed.fileId != id ||
                    reviewed.created != basic.creationTime.windowsTimeStamp ||
                    !directory && (reviewed.size != info.standardInformation.endOfFile ||
                        reviewed.writtenTicks != basic.lastWriteTime.windowsTimeStamp ||
                        reviewed.changedTicks != basic.changeTime.windowsTimeStamp)) changedSelection()
            }
            return entry
        } catch (e: Throwable) {
            entry.close()
            throw e
        }
    }

    override fun reader(path: String): Reader = SmbReader(link, open(path, false, false) as SmbFile, false)
    override fun mkdir(path: String) = disk.mkdir(smb(path))

    override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
        require(link.maxWrite > 0) { msg(R.string.write_limit_missing) }
        disk.openFile(smb(path), EnumSet.of(AccessMask.FILE_WRITE_DATA, AccessMask.FILE_READ_ATTRIBUTES),
            null, readOnly, SMB2CreateDisposition.FILE_CREATE, noLinks).use { file ->
            created()
            var offset = 0L
            val stream = object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    var sent = 0
                    while (sent < len) {
                        val count = minOf(link.maxWrite, len - sent)
                        val n = file.write(b, offset, off + sent, count)
                        if (n !in 1L..count.toLong()) throw RemoteProblem(msg(R.string.smb_write_incomplete))
                        offset += n
                        sent += n.toInt()
                    }
                }
            }
            content(stream)
            if (offset != length) throw RemoteProblem(msg(R.string.smb_write_length))
            file.flush()
        }
    }

    override fun rename(path: String, to: String, directory: Boolean) {
        open(path, directory, true).use { it.rename(smb(to), false) }
    }

    override fun remove(path: String, directory: Boolean, expected: Proof?, control: Control) {
        // Read, hash and mark the same handle for deletion, denying writers and renames while held.
        open(path, directory, true).use { entry ->
            if (expected != null) SmbReader(link, entry as SmbFile, false).confirmOriginal(expected, control)
            control.check()
            entry.deleteOnClose()
        }
    }

    override fun checkCandidate(item: Item) { smb(item.name) }

    override fun checkFolder(path: String, expected: Item?) {
        open(path, true, false, expected).close()
    }

    override fun deleteOne(pick: Picked, check: () -> Unit) {
        open(pick.path, pick.item.folder, true, pick.item).use { entry ->
            check()
            entry.deleteOnClose()
        }
    }

    override fun close() = link.close()
}
