package cn.duoshelf

import org.apache.commons.net.ftp.FTPReply
import java.io.OutputStream

internal fun Server.scope(share: String) = listOf(protocol.name, host.lowercase(), port, share.lowercase()).joinToString("|")

internal fun remoteTree(login: Login, share: String): DeleteTree {
    require(validName(share)) { msg(R.string.open_share) }
    return when (login.server.protocol) {
        Protocol.SMB -> SmbTree(login, share)
        Protocol.SFTP -> SshTree(login, share)
        Protocol.FTP, Protocol.FTPS -> FtpTree(login, share)
        Protocol.DAV, Protocol.DAVS -> DavTree(login, share)
    }
}

private fun TransferTree.unused(path: String) {
    if (children(path.parentPath()).any { it.name.equals(path.leaf(), true) })
        throw RemoteProblem(msg(R.string.name_taken_refresh))
}

private class SshTree(login: Login, share: String) : DeleteTree {
    override val scope = login.server.scope(share)
    private val connection = SftpSession(login)
    private val ftp = connection.channel
    private fun path(value: String) = connection.literal(value.ifEmpty { "/" })

    override fun children(folder: String): List<Item> {
        val attr = ftp.lstat(path(folder))
        if (attr.isLink || !attr.isDir) throw RemoteProblem(msg(R.string.folder_required))
        return ftp.ls(path(folder)).filterNot { it.filename == "." || it.filename == ".." }.map {
            Item(it.filename, it.attrs.isDir, it.attrs.size, (it.attrs.mTime.toLong() and 0xffffffffL) * 1000,
                it.attrs.isLink || !it.attrs.isDir && !it.attrs.isReg)
        }
    }

    override fun reader(path: String) = connection.reader(path, false)
    override fun mkdir(path: String) = ftp.mkdir(path)
    override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
        unused(path)
        ftp.put(path(path)).use {
            created()
            content(it)
        }
    }
    override fun rename(path: String, to: String, directory: Boolean) {
        unused(to)
        ftp.rename(path(path), path(to))
    }
    override fun remove(path: String, directory: Boolean, expected: Proof?, control: Control) {
        if (expected != null) reader(path).use { it.confirmOriginal(expected, control) }
        val attr = ftp.lstat(path(path))
        if (attr.isLink || attr.isDir != directory || expected != null && (attr.size != expected.stamp.size ||
                (attr.mTime.toLong() and 0xffffffffL) != expected.stamp.modified))
            throw RemoteProblem(msg(R.string.remote_item_changed))
        control.check()
        if (directory) ftp.rmdir(path(path)) else ftp.rm(path(path))
    }
    override fun checkFolder(path: String, expected: Item?) {
        val attr = ftp.lstat(path(path))
        if (attr.isLink || !attr.isDir) changedSelection()
    }
    override fun deleteOne(pick: Picked, check: () -> Unit) {
        val target = path(pick.path)
        val attr = ftp.lstat(target)
        val item = pick.item
        if (attr.isLink || attr.isDir != item.folder || !item.folder && (!attr.isReg ||
            attr.size != item.size || (attr.mTime.toLong() and 0xffffffffL) * 1000 != item.modified)) changedSelection()
        check()
        if (item.folder) ftp.rmdir(target) else ftp.rm(target)
    }
    override fun close() = connection.close()
}

private class FtpTree(private val login: Login, private val share: String) : DeleteTree {
    override val scope = login.server.scope(share)
    private var connection: FtpSession? = null
    private val session get() = connection ?: FtpSession(login).also {
        it.client.setListHiddenFiles(true)
        connection = it
    }
    private val ftp get() = session.client

    private fun ensure(success: Boolean) {
        if (!success) throw RemoteProblem(msg(R.string.ftp_operation_failed, ftp.replyCode))
    }

    override fun children(folder: String): List<Item> {
        val path = folder.ifEmpty { "/" }
        val entries = if (ftp.hasFeature("MLST")) ftp.mlistDir(path) else ftp.listFiles(path)
        ensure(FTPReply.isPositiveCompletion(ftp.replyCode))
        return entries.filter { it.name != "." && it.name != ".." }.map {
            Item(it.name, it.isDirectory, it.size, it.timestamp?.timeInMillis ?: 0L,
                !it.isDirectory && !it.isFile || it.isSymbolicLink)
        }
    }
    override fun reader(path: String): Reader = Network.open(login,
        Remote(login.server, share, path.removePrefix("/").replace('/', '\\')))
    override fun mkdir(path: String) = ensure(ftp.makeDirectory(path))
    override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
        unused(path)
        var failure: Exception? = null
        try {
            val out = ftp.storeFileStream(path) ?: throw RemoteProblem(msg(R.string.ftp_write_denied))
            out.use {
                try {
                    created()
                    content(it)
                } catch (e: Exception) {
                    // A cancelled or failed source can still leave a healthy data socket.
                    // Finish the staging write before trying to remove its temporary name.
                    failure = e
                }
                it.flush()
                session.finishStore()
            }
            ensure(ftp.completePendingCommand())
        } catch (e: Exception) {
            // Never reuse a control connection with a possible late STOR reply.
            close()
            val original = failure ?: throw e
            if (original !== e) original.addSuppressed(e)
            throw original
        }
        failure?.let { throw it }
    }
    override fun rename(path: String, to: String, directory: Boolean) {
        unused(to)
        ensure(ftp.rename(path, to))
    }
    override fun remove(path: String, directory: Boolean, expected: Proof?, control: Control) {
        if (expected != null) {
            reader(path).use { it.confirmOriginal(expected, control) }
            val now = children(path.parentPath()).singleOrNull { it.name == path.leaf() }
            if (now == null || now.unsafe || now.folder || now.size != expected.stamp.size ||
                now.modified != expected.stamp.modified) throw RemoteProblem(msg(R.string.remote_item_changed))
        }
        control.check()
        ensure(if (directory) ftp.removeDirectory(path) else ftp.deleteFile(path))
    }
    private fun current(path: String): Item {
        if (ftp.hasFeature("MLST")) {
            val file = ftp.mlistFile(path) ?: changedSelection()
            if (file.isSymbolicLink || !file.isDirectory && !file.isFile) changedSelection()
            return Item(path.leaf(), file.isDirectory, file.size, file.timestamp?.timeInMillis ?: 0L)
        }
        return children(path.parentPath()).singleOrNull { it.name == path.leaf() && !it.unsafe }
            ?: changedSelection()
    }
    override fun checkFolder(path: String, expected: Item?) {
        if (!current(path).folder) changedSelection()
    }
    override fun deleteOne(pick: Picked, check: () -> Unit) {
        val item = current(pick.path)
        if (item.folder != pick.item.folder || !item.folder && item != pick.item) changedSelection()
        check()
        ensure(if (item.folder) ftp.removeDirectory(pick.path) else ftp.deleteFile(pick.path))
    }
    override fun close() {
        connection?.close()
        connection = null
    }
}

internal class DavTree(login: Login, share: String, private val dav: Dav = Dav(login)) : DeleteTree {
    override val scope = login.server.scope(share)
    override fun children(folder: String) = dav.list(folder)
    override fun checkFolder(path: String, expected: Item?) = Unit // DAV paths are resolved by the server.
    override fun checkCandidate(item: Item) {
        if (item.folder) throw RemoteProblem(msg(R.string.dav_delete_warning))
        dav.requireStrongTag(item.etag)
    }
    override fun deleteOne(pick: Picked, check: () -> Unit) {
        checkCandidate(pick.item)
        check()
        dav.remove(pick.path, pick.item.etag)
    }
    override fun reader(path: String) = dav.reader(path)
    override fun mkdir(path: String) = dav.mkdir(path)
    override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
        dav.put(path, length, content)
        created()
    }
    override fun rename(path: String, to: String, directory: Boolean) = dav.move(path, to, directory)
    override fun remove(path: String, directory: Boolean, expected: Proof?, control: Control) {
        // WebDAV DELETE on a collection is recursive. Never dispatch it on a user's directory.
        if (directory) throw RemoteProblem(msg(R.string.dav_keep_folders))
        val tag = if (expected == null) reader(path).use { it.stamp().serverId } else {
            reader(path).use { it.confirmOriginal(expected, control) }
            expected.stamp.serverId
        }
        control.check()
        dav.remove(path, tag)
    }
}
