package cn.duoshelf

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CompletionFilter
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.messages.SMB2ChangeNotifyResponse
import com.hierynomus.smbj.share.Directory
import java.io.Closeable
import java.util.EnumSet
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** One serialized, read-only session per visible directory, separate from file transfers. */
internal class RemoteChanges(private val place: Place.Share, private val book: Connections) : Closeable {
    private var smb: Link? = null
    private var ftp: FtpSession? = null
    private var ssh: SftpSession? = null
    private var directory: Directory? = null
    @Volatile private var pending: Future<SMB2ChangeNotifyResponse>? = null
    private var canNotify = true

    val notified get() = pending?.isDone == true
    val watching get() = pending != null

    /** Arm before listing, including after a notification, so a change during the read isn't lost.
     * Always re-list: notifications may be coalesced, overflow or omit one half of a rename. */
    private fun watch(link: Link) {
        if (!canNotify || place.share.isEmpty()) return
        val last = pending
        if (last != null && !last.isDone) return
        try {
            if (last != null) {
                val status = last.get(1, TimeUnit.SECONDS).header.statusCode
                // Success or STATUS_NOTIFY_ENUM_DIR (change buffer overflow).
                check(status == 0L || status == 0x10cL)
            }
            val dir = directory ?: link.disk(place.share).openDirectory(place.path,
                EnumSet.of(AccessMask.FILE_LIST_DIRECTORY), null, EnumSet.allOf(SMB2ShareAccess::class.java),
                SMB2CreateDisposition.FILE_OPEN, null).also { directory = it }
            pending = dir.watchAsync(EnumSet.of(
                SMB2CompletionFilter.FILE_NOTIFY_CHANGE_FILE_NAME,
                SMB2CompletionFilter.FILE_NOTIFY_CHANGE_DIR_NAME,
                SMB2CompletionFilter.FILE_NOTIFY_CHANGE_SIZE,
                SMB2CompletionFilter.FILE_NOTIFY_CHANGE_LAST_WRITE,
                SMB2CompletionFilter.FILE_NOTIFY_CHANGE_ATTRIBUTES
            ), false)
        } catch (_: Exception) {
            // Many appliances allow LIST but reject CHANGE_NOTIFY. Keep that session for polling.
            canNotify = false
            pending = null
            runCatching { directory?.close() }
            directory = null
        }
    }

    fun read(): List<Item> {
        val path = "/" + place.path.replace('\\', '/')
        if (smb == null && ssh == null && ftp == null) {
            require(place.path.isEmpty() || place.path.split('\\').all(::validName))
            book.login(place.id).use { login ->
                when (login.server.protocol) {
                    Protocol.SMB -> {
                        if (place.share.isEmpty()) return Network.list(login, "", place.path).items
                        require(validName(place.share))
                        smb = Link.open(login)
                    }
                    Protocol.SFTP -> ssh = SftpSession(login)
                    Protocol.FTP, Protocol.FTPS -> ftp = FtpSession(login)
                    Protocol.DAV, Protocol.DAVS -> return Network.list(login, place.share, place.path).items
                }
            }
        }
        smb?.let { link ->
            watch(link)
            return Smb.list(link, place.share, place.path).items
        }
        val listing = ssh?.list(path) ?: checkNotNull(ftp).list(path)
        return listing.sortedFiles()
    }

    override fun close() {
        // With CHANGE_NOTIFY outstanding the SMB transport belongs only to this watcher.
        // Dropping it also releases all server handles without waiting for a change.
        pending = null
        directory = null
        runCatching { smb?.close() }
        runCatching { ssh?.close() }
        runCatching { ftp?.close() }
        smb = null
        ssh = null
        ftp = null
    }
}
