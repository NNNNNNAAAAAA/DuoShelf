package cn.duoshelf

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.UserInfo
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.Base64
import javax.net.ssl.SSLContext

class RemoteProblem(message: String) : IOException(message)
class HostIdentity(val fingerprint: String, val changed: Boolean) :
    IOException(if (changed) msg(R.string.ssh_key_changed) else msg(R.string.check_fingerprint))

internal fun List<Item>.sortedFiles() = filter { validName(it.name) }
    .sortedWith(compareByDescending<Item> { it.folder }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })

object Network {
    fun list(login: Login, share: String, path: String): Listing {
        require(path.isEmpty() || path.split('\\').all(::validName)) { msg(R.string.invalid_directory_path) }
        val server = login.server
        val unix = "/" + path.replace('\\', '/')
        val items = when (server.protocol) {
            Protocol.SMB -> return Smb.list(login, share, path)
            Protocol.SFTP -> SftpSession(login).use { it.list(unix) }
            Protocol.FTP, Protocol.FTPS -> FtpSession(login).use { it.list(unix) }
            Protocol.DAV, Protocol.DAVS -> Dav(login).list(unix)
        }
        return Listing(items.sortedFiles(), server.protocol.title)
    }

    fun open(login: Login, remote: Remote): Reader {
        require(login.server == remote.server)
        val path = "/" + remote.path.replace('\\', '/')
        return when (remote.server.protocol) {
            Protocol.SMB -> Smb.open(login, remote)
            Protocol.SFTP -> SftpSession(login).reader(path)
            Protocol.FTP, Protocol.FTPS -> FtpReader(login, path)
            Protocol.DAV, Protocol.DAVS -> Dav(login).reader(path)
        }
    }
}

/** Reuse the current stream for consecutive reads, re-opening on seek only. */
internal abstract class StreamReader : Reader {
    private var stream: InputStream? = null
    private var offset = -1L
    override val maxRead = 512 * KIB

    // Opt in only when stamp() closes the old stream and the next read opens a new one.
    open val replayEarlyEof: Boolean get() = false
    protected abstract fun streamAt(position: Long): InputStream
    protected fun resetStream() {
        val old = stream
        stream = null
        offset = -1
        runCatching { old?.close() }
    }
    @Synchronized
    override fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int {
        if (at != offset || stream == null) {
            resetStream()
            stream = streamAt(at)
            offset = at
        }
        val n = stream!!.read(buffer, start, length)
        if (n > 0) offset += n
        return n
    }
    override fun close() = resetStream()
}

internal class SftpSession(login: Login) : Closeable {
    private val session = JSch().getSession(login.user, login.server.host, login.server.port)
    val channel: ChannelSftp
    private val pin = login.pin

    init {
        var mismatch: HostIdentity? = null
        // Strict checking is performed by JSch before any user authentication.
        session.hostKeyRepository = object : HostKeyRepository {
            override fun check(host: String, key: ByteArray): Int {
                val digest = Base64.getEncoder().withoutPadding().encodeToString(sha256().digest(key))
                val actual = "SHA256:" + digest
                if (pin == actual) return HostKeyRepository.OK
                mismatch = HostIdentity(actual, pin.isNotEmpty())
                return if (pin.isEmpty()) HostKeyRepository.NOT_INCLUDED else HostKeyRepository.CHANGED
            }
            override fun getHostKey(): Array<HostKey> = emptyArray()
            override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
            override fun add(hostkey: HostKey?, userinfo: UserInfo?) = Unit
            override fun remove(host: String?, type: String?) = Unit
            override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
            override fun getKnownHostsRepositoryID() = "DuoShelf"
        }
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", "password")
        session.setConfig("MaxAuthTries", "1")
        val secret = login.secret()
        try {
            val bytes = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(secret))
            val encoded = ByteArray(bytes.remaining()).also { bytes.get(it) }
            try { session.setPassword(encoded) } finally {
                encoded.fill(0)
                if (bytes.hasArray()) bytes.array().fill(0)
            }
            session.timeout = 15_000
            session.connect(8_000)
            channel = (session.openChannel("sftp") as ChannelSftp).apply { connect(8_000) }
        } catch (e: Throwable) {
            session.disconnect()
            mismatch?.let { throw it }
            if (e is JSchException && e.message?.contains("Auth fail") == true)
                throw RemoteProblem(msg(R.string.sftp_login_failed))
            throw e
        } finally { secret.fill('\u0000') }
    }

    // JSch accepts glob patterns for ls/get. Treat server-provided names as literals.
    fun literal(path: String) = path.replace("*", "\\*").replace("?", "\\?")
    fun list(path: String): List<Item> = channel.ls(literal(path)).mapNotNull { item ->
        if (item.attrs.isLink) return@mapNotNull null
        Item(item.filename, item.attrs.isDir, item.attrs.size, (item.attrs.mTime.toLong() and 0xffffffffL) * 1000)
    }
    fun reader(path: String, closeSession: Boolean = true): Reader = object : StreamReader() {
        override fun streamAt(position: Long): InputStream = channel.get(literal(path), null, position)
        override fun stamp(): Stamp {
            resetStream()
            val attrs = channel.lstat(literal(path))
            if (attrs.isDir || attrs.isLink) throw RemoteProblem(msg(R.string.read_regular_only))
            return Stamp(attrs.size, attrs.mTime.toLong() and 0xffffffffL, 0, 0, 0, pin)
        }
        override fun close() {
            super.close()
            if (closeSession) this@SftpSession.close()
        }
    }
    override fun close() {
        channel.disconnect()
        session.disconnect()
    }
}

/** Require the protected data connection to use the authenticated server identity. */
private class ProtectedFtp : FTPSClient(false, SSLContext.getDefault()) {
    private var upload: javax.net.ssl.SSLSocket? = null

    init { setEndpointCheckingEnabled(true) }

    override fun _openDataConnection_(command: String, arg: String?): java.net.Socket? {
        upload = null
        val socket = super._openDataConnection_(command, arg) ?: return null
        try {
            val control = _socket_ as javax.net.ssl.SSLSocket
            if (socket !is javax.net.ssl.SSLSocket ||
                socket.session.peerCertificates.first() != control.session.peerCertificates.first()) {
                throw javax.net.ssl.SSLHandshakeException(msg(R.string.ftps_cert_mismatch))
            }
            if (command == "STOR") upload = socket
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    fun finishStore() {
        val socket = upload ?: return
        upload = null
        if (socket.session.protocol != "TLSv1.3") return
        // Android can reset a write-only TLS connection if session tickets are still unread.
        // Let the TLS provider consume post-handshake records before it sends close_notify.
        // STOR has no application bytes in this direction. The final FTP reply is still required.
        val timeout = socket.soTimeout
        try {
            socket.soTimeout = 60
            if (socket.inputStream.read() != -1) throw RemoteProblem(msg(R.string.ftps_unexpected_data))
        } catch (_: java.net.SocketTimeoutException) {
            // Expected on a healthy server, which is waiting for our end of stream.
        } finally {
            socket.soTimeout = timeout
        }
    }
}

internal class FtpSession(login: Login) : Closeable {
    val client: FTPClient = if (login.server.protocol == Protocol.FTPS) {
        ProtectedFtp()
    } else FTPClient()

    init {
        val secret = login.secret()
        try {
            with(client) {
                connectTimeout = 8_000
                defaultTimeout = 15_000
                setDataTimeout(Duration.ofSeconds(15))
                controlEncoding = "UTF-8"
                setIpAddressFromPasvResponse(false)
                connect(login.server.host, login.server.port)
                if (!FTPReply.isPositiveCompletion(replyCode)) throw RemoteProblem(msg(R.string.ftp_refused))
                if (!login(login.user, String(secret))) throw RemoteProblem(msg(R.string.ftp_login_failed))
                if (this is FTPSClient) {
                    execPBSZ(0)
                    execPROT("P")
                }
                enterLocalPassiveMode()
                if (!setFileType(FTP.BINARY_FILE_TYPE)) throw RemoteProblem(msg(R.string.ftp_binary_mode))
            }
        } catch (e: Throwable) {
            close()
            throw e
        } finally { secret.fill('\u0000') }
    }

    fun finishStore() { (client as? ProtectedFtp)?.finishStore() }

    fun list(path: String): List<Item> {
        val files = if (client.hasFeature("MLST")) client.mlistDir(path) else client.listFiles(path)
        if (!FTPReply.isPositiveCompletion(client.replyCode)) throw RemoteProblem(msg(R.string.ftp_directory))
        return files.filter { it.isDirectory || it.isFile }.map {
            Item(it.name, it.isDirectory, it.size, it.timestamp?.timeInMillis ?: 0L)
        }
    }
    override fun close() { runCatching { client.disconnect() } }
}

private class FtpReader(private val login: Login, private val path: String) : StreamReader() {
    override val replayEarlyEof get() = true
    private var data: FtpSession? = null
    override fun stamp(): Stamp {
        resetStream()
        data?.close()
        data = null
        return FtpSession(login).use {
            val file = it.client.mlistFile(path) ?: it.client.listFiles(path).singleOrNull()
                ?: throw RemoteProblem(msg(R.string.no_file_info))
            if (!file.isFile) throw RemoteProblem(msg(R.string.read_regular_only))
            Stamp(file.size, file.timestamp?.timeInMillis ?: 0L, 0, 0, 0, login.server.protocol.name)
        }
    }
    override fun streamAt(position: Long): InputStream {
        data?.close()
        val session = FtpSession(login)
        data = session
        val client = session.client
        if (position != 0L) client.restartOffset = position
        return client.retrieveFileStream(path)
            ?: throw RemoteProblem(msg(R.string.ftp_read_failed))
    }
    override fun close() {
        super.close()
        data?.close()
    }
}
