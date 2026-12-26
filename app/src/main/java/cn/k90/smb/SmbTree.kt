package cn.k90.smb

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
internal class SmbTree(login: Login, share: String) : TransferTree {
    override val scope = login.server.scope(share)
    private val link = Link.open(login)
    private val disk = try { link.disk(share) } catch (e: Throwable) { link.close(); throw e }
    private val readOnly = EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ)
    private val noLinks = EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)

    private fun smb(path: String): String {
        val parts = path.removePrefix("/").split('/')
        require(path.isEmpty() || parts.all { validName(it) && it.none { c -> c in "*?\"<>|" } &&
            !it.endsWith(' ') && !it.endsWith('.') }) { "SMB 路径含有不支持的字符" }
        return parts.joinToString("\\")
    }

    override fun children(folder: String): List<Item> =
        disk.list(smb(folder), FileIdBothDirectoryInformation::class.java, null,
            EnumSet.of(AccessMask.FILE_LIST_DIRECTORY, AccessMask.FILE_READ_ATTRIBUTES))
            .filter { it.fileName != "." && it.fileName != ".." }.map {
                Item(it.fileName, it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L,
                    it.endOfFile, it.lastWriteTime.toEpochMillis(),
                    it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L,
                    fileId = it.fileId.takeUnless { id -> id == -1L } ?: 0L)
            }

    private fun open(path: String, directory: Boolean, deleting: Boolean): DiskEntry {
        require(path.isNotEmpty())
        val access = EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES)
        if (!directory) access.add(AccessMask.FILE_READ_DATA)
        if (deleting) access.add(AccessMask.DELETE)
        val entry = if (directory)
            disk.openDirectory(smb(path), access, null, readOnly, SMB2CreateDisposition.FILE_OPEN, noLinks)
        else disk.openFile(smb(path), access, null, readOnly, SMB2CreateDisposition.FILE_OPEN, noLinks)
        try {
            val info = entry.fileInformation
            if (info.standardInformation.isDirectory != directory ||
                info.basicInformation.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L)
                throw RemoteProblem("不能操作链接或已变化的 SMB 文件")
            return entry
        } catch (e: Throwable) {
            entry.close()
            throw e
        }
    }

    override fun reader(path: String): Reader = SmbReader(link, open(path, false, false) as SmbFile, false)
    override fun mkdir(path: String) = disk.mkdir(smb(path))

    override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
        require(link.maxWrite > 0) { "服务器没有提供有效的写入上限" }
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
                        if (n !in 1L..count.toLong()) throw RemoteProblem("SMB 写入未完成")
                        offset += n
                        sent += n.toInt()
                    }
                }
            }
            content(stream)
            if (offset != length) throw RemoteProblem("SMB 写入长度不一致")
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

    override fun close() = link.close()
}
