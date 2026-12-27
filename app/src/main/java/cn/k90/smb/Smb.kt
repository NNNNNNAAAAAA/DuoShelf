package cn.k90.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import java.io.Closeable
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** Only owned in memory. Never put this in an intent, log, bundle or checkpoint. */
class Login(val server: Server, val user: String, val domain: String, private val password: CharArray,
            val pin: String = "") : Closeable {
    private var closed = false
    init {
        require(user.isNotBlank() && user.none { it < ' ' } && password.none { it == '\r' || it == '\n' }) { "请输入有效的账户信息" }
    }
    @Synchronized fun secret(): CharArray {
        check(!closed) { "连接已断开，请重新登录" }
        return password.copyOf()
    }
    @Synchronized fun context(): AuthenticationContext {
        check(!closed)
        return AuthenticationContext(user, password, domain)
    }
    fun duplicate() = Login(server, user, domain, secret(), pin)
    @Synchronized override fun close() { closed = true; password.fill('\u0000') }
}

data class Item(val name: String, val folder: Boolean, val size: Long, val modified: Long,
                val unsafe: Boolean = false,
                // Optional directory identity. Not a substitute for file content verification.
                val fileId: Long = 0L,
                val created: Long = 0L, val etag: String = "", val hidden: Boolean = false,
                val writtenTicks: Long = 0L, val changedTicks: Long = 0L)
data class Listing(val items: List<Item>, val protocol: String)

internal class Link private constructor(
    private val client: SMBClient,
    private val connection: Connection,
    val session: Session
) : Closeable {
    val serverId: String get() = connection.connectionContext.serverGuid.toString()
    val maxWrite = minOf(connection.negotiatedProtocol.maxWriteSize,
        if (connection.connectionContext.supportsMultiCredit()) 512 * KIB else 64 * KIB)
    val maxRead = minOf(connection.negotiatedProtocol.maxReadSize,
        if (connection.connectionContext.supportsMultiCredit()) 2 * MIB else 64 * KIB)
    val protocol: String get() = connection.negotiatedProtocol.dialect.name
        .replace("SMB_", "SMB ").replace('_', '.')

    fun disk(name: String): DiskShare = session.connectShare(name) as? DiskShare
        ?: throw IllegalArgumentException("该共享不是文件目录")

    override fun close() {
        // Each Link has a dedicated SMBClient. Drop its transport after closing all
        // read handles, without an extra blocking tree-disconnect / LOGOFF round trip.
        session.authenticationContext.password.fill('\u0000')
        client.close()
    }

    companion object {
        fun open(login: Login, playback: Boolean = false): Link {
            val config = SmbConfig.builder()
                .withReadBufferSize(2 * MIB)
                .withDirectoryLeasingEnabled(false)
                .withTimeout(12, TimeUnit.SECONDS)
                // A buffered player may be silent for minutes. The reader thread must
                // stay up between requests. Actual SMB operations still time out above.
                .withSoTimeout(if (playback) 0L else 25L, TimeUnit.SECONDS)
                .build()
            val client = SMBClient(config)
            val auth = login.context()
            try {
                val connection = client.connect(login.server.host, login.server.port)
                val session = connection.authenticate(auth)
                if (session.isGuest || session.isAnonymous) {
                    throw IllegalArgumentException("服务器只返回了访客身份，请使用可读取共享的 Windows 账户")
                }
                return Link(client, connection, session)
            } catch (e: Throwable) {
                auth.password.fill('\u0000')
                client.close()
                throw e
            }
        }
    }
}

internal fun FileIdBothDirectoryInformation.toItem() =
    Item(fileName, fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L,
        endOfFile, lastWriteTime.toEpochMillis(),
        fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L,
        fileId = fileId.takeUnless { it == -1L } ?: 0L, created = creationTime.windowsTimeStamp,
        hidden = fileAttributes and FileAttributes.FILE_ATTRIBUTE_HIDDEN.value != 0L,
        writtenTicks = lastWriteTime.windowsTimeStamp, changedTicks = changeTime.windowsTimeStamp)

object Smb {
    fun list(login: Login, share: String, path: String): Listing = Link.open(login).use { list(it, share, path) }

    internal fun list(link: Link, share: String, path: String): Listing {
        val items = if (share.isEmpty()) {
            require(path.isEmpty())
            // Invoke only NetShareEnum level 1 on this already authenticated host.
            val rpc = SMBTransportFactories.SRVSVC.getTransport(link.session)
            ServerService(rpc).shares1.filter { it.type and 0xffff == 0 && validName(it.netName) }
                .map { Item(it.netName, true, 0, 0) }
        } else {
            require(validName(share) && (path.isEmpty() || path.split('\\').all(::validName)))
            val disk = link.disk(share)
            disk.list(path, FileIdBothDirectoryInformation::class.java, null,
                EnumSet.of(AccessMask.FILE_LIST_DIRECTORY, AccessMask.FILE_READ_ATTRIBUTES))
                .filter { validName(it.fileName) }
                .map { it.toItem() }
        }
        return Listing(items.sortedWith(compareByDescending<Item> { it.folder }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }), link.protocol)
    }

    fun open(login: Login, remote: Remote, playback: Boolean = false): Reader {
        require(login.server == remote.server) { "连接的服务器与断点不一致" }
        val link = Link.open(login, playback)
        try {
            // FILE_OPEN never creates a file. Deny concurrent writers and replacements
            // while permitting the other read handles for this same download.
            val file = link.disk(remote.share).openFile(remote.path,
                EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
                null, EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN, null)
            return SmbReader(link, file)
        } catch (e: Throwable) {
            link.close()
            throw e
        }
    }
}

internal class SmbReader(private val link: Link, private val file: SmbFile, private val ownsLink: Boolean = true) : Reader {
    override val maxRead = link.maxRead
    override fun stamp(): Stamp {
        val info = file.fileInformation
        require(!info.standardInformation.isDirectory) { "只能读取普通文件" }
        val basic = info.basicInformation
        return Stamp(info.standardInformation.endOfFile, basic.lastWriteTime.windowsTimeStamp,
            basic.changeTime.windowsTimeStamp, basic.creationTime.windowsTimeStamp,
            info.internalInformation.indexNumber, link.serverId)
    }

    override fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int =
        file.read(buffer, at, start, minOf(length, maxRead))

    override fun close() {
        try { runCatching { file.close() } } finally { if (ownsLink) link.close() }
    }
}

// Multiple sessions spread receive/verification work across cores. More than four
// workers pipeline independent READs on those sessions instead of multiplying logins.
class Sources(private val open: () -> Reader) : Closeable {
    private val handles = mutableListOf<Reader>()
    fun obtain(workers: Int, control: Control): List<Reader> {
        val needed = workers.coerceIn(1, 4)
        while (handles.size < needed) {
            control.check()
            val reader = open()
            handles += reader
            if (handles.size > 1 && reader.stamp() != handles.first().stamp()) throw SourceChanged()
        }
        return handles.take(needed)
    }

    override fun close() {
        handles.asReversed().forEach { runCatching { it.close() } }
        handles.clear()
    }
}

private fun Throwable.apiError() = generateSequence(this) { it.cause }.filterIsInstance<SMBApiException>().firstOrNull()

fun Throwable.retryable(): Boolean {
    if (generateSequence(this) { it.cause }.take(12).any {
        it is HostIdentity || it is RemoteProblem || it is LocalFailure ||
            it is SourceChanged || it is Stopped || it is IllegalArgumentException ||
            it is javax.net.ssl.SSLHandshakeException || it is javax.net.ssl.SSLPeerUnverifiedException ||
            it is java.security.cert.CertificateException || it is SecurityException
    }) return false
    val code = apiError()?.status?.name
    if (code != null) return code in setOf("STATUS_NETWORK_NAME_DELETED", "STATUS_CONNECTION_DISCONNECTED",
        "STATUS_NETWORK_SESSION_EXPIRED", "STATUS_IO_TIMEOUT", "STATUS_USER_SESSION_DELETED",
        "STATUS_CONNECTION_RESET", "STATUS_FILE_CLOSED")
    return this is ReadFailure || generateSequence(this) { it.cause }.any {
        it is IOException || it is java.util.concurrent.TimeoutException
    }
}

fun Throwable.explain(): String {
    if (this is ReadFailure && cause != null && !retryable()) return cause!!.explain()
    if (generateSequence(this) { it.cause }.take(12).any {
            it is javax.net.ssl.SSLHandshakeException || it is javax.net.ssl.SSLPeerUnverifiedException ||
                it is java.security.cert.CertificateException
        }) return "TLS 验证失败，请检查服务器证书、域名和设备时间"
    val status = apiError()?.status?.name
    return when (status) {
        "STATUS_LOGON_FAILURE", "STATUS_WRONG_PASSWORD", "STATUS_NO_SUCH_USER" -> "登录失败，请检查用户名、域和密码。请使用账户密码，不能使用 PIN。"
        "STATUS_ACCOUNT_LOCKED_OUT", "STATUS_ACCOUNT_DISABLED" -> "账户已被锁定或禁用，请检查 Windows 账户状态"
        "STATUS_DIRECTORY_NOT_EMPTY" -> "目录中仍有项目，请刷新后核对"
        "STATUS_CANNOT_DELETE" -> "服务器不允许删除，请检查权限和只读属性"
        "STATUS_ACCESS_DENIED" -> "没有所需的访问权限，请核对共享和文件权限"
        "STATUS_OBJECT_NAME_NOT_FOUND", "STATUS_OBJECT_PATH_NOT_FOUND" -> "文件或路径已不存在，请刷新目录"
        "STATUS_OBJECT_NAME_COLLISION" -> "目标已存在，未覆盖"
        "STATUS_DISK_FULL" -> "服务器剩余空间不足"
        "STATUS_SHARING_VIOLATION" -> "文件可能正在写入，请等待写入结束后重试"
        "STATUS_BAD_NETWORK_NAME" -> "未找到该共享，请核对共享名"
        null -> when (this) {
            is LocalFailure, is RemoteProblem, is HostIdentity, is SourceChanged, is IllegalArgumentException -> message ?: "任务无法继续"
            is java.net.UnknownHostException -> "无法解析主机名，请核对 NAS 地址"
            is ReadFailure -> "读取中断或文件提前结束，请检查网络及源文件"
            is IOException -> "无法连接或连接已中断，请核对 Wi-Fi、NAS 地址和端口"
            else -> "操作失败（" + javaClass.simpleName + "），请检查连接和共享设置"
        }
        else -> "SMB 请求失败（$status）"
    }
}
