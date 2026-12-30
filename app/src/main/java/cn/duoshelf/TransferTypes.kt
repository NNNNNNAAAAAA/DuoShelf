package cn.duoshelf

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

const val KIB = 1024
const val MIB = 1024 * KIB
// The checkpoint unit never changes when the phone reconnects or retunes.
const val PART = 4 * MIB
const val MAX_PARTS = 262_144
const val BUFFER_BUDGET = 8 * MIB
val REQUEST_KIB = listOf(64, 128, 256, 512, 1024, 2048)

enum class Protocol(val title: String, val port: Int, private val captionId: Int) {
    SMB("SMB / CIFS", 445, R.string.smb_caption),
    SFTP("SFTP", 22, R.string.sftp_caption),
    FTPS("FTPS", 21, R.string.ftps_caption),
    FTP("FTP", 21, R.string.plain_caption),
    DAVS("WebDAV · HTTPS", 443, R.string.davs_caption),
    DAV("WebDAV · HTTP", 80, R.string.plain_caption);

    val caption get() = msg(captionId)
    val isPlain get() = this == FTP || this == DAV
}

data class Server(val host: String, val port: Int = 445, val protocol: Protocol = Protocol.SMB) {
    init {
        require(host.isNotBlank() && host.length <= 253 &&
            host.none { it.isWhitespace() || it in "\\/@?#\u0000" } && port in 1..65535) {
            msg(R.string.host_and_port)
        }
    }

    override fun toString(): String = if (port == protocol.port) host else "$host:$port"
}

fun validName(name: String) = name.isNotEmpty() && name != "." && name != ".." &&
    name.none { it < ' ' || it in "/\\:" }

data class Remote(val server: Server, val share: String, val path: String) {
    init {
        require(validName(share) && path.split('\\').all(::validName)) { msg(R.string.invalid_remote_path) }
    }
    val name get() = path.substringAfterLast('\\')
}

// Windows 100 ns timestamps are retained as-is, including the metadata change time.
data class Stamp(
    val size: Long, val modified: Long, val changed: Long, val created: Long,
    val index: Long, val serverId: String
) {
    init {
        require(size in 0..MAX_PARTS.toLong() * PART) { msg(R.string.size_over_tib) }
    }
}

data class Plan(val workers: Int = 4, val request: Int = 512 * KIB) {
    init {
        require(workers in 1..16 && request in 1..2 * MIB)
    }
    fun bounded(maxRead: Int): Plan {
        require(maxRead > 0) { msg(R.string.invalid_read_limit) }
        return copy(request = minOf(request, maxRead, BUFFER_BUDGET / workers))
    }
    override fun toString() = msg(R.string.workers, workers) + " · " + if (request % KIB == 0) msg(R.string.kib_count, request / KIB) else "$request B"
}

class SourceChanged : IOException(msg(R.string.resume_source_changed))
class LocalFailure(message: String, cause: Throwable? = null) : IOException(message, cause)
class ReadFailure(cause: Throwable) : IOException(cause)
class Stopped : IOException(msg(R.string.stopped))

enum class Stop { PAUSE, CANCEL }

class Control(private val onStop: (() -> Unit)? = null) {
    private val action = AtomicReference<Stop?>()
    val reason: Stop? get() = action.get()
    fun stop(reason: Stop) { if (action.compareAndSet(null, reason)) onStop?.invoke() }
    @Volatile var holding = false
        private set
    fun toggleHold() { holding = !holding }
    fun check() {
        while (holding && reason == null) Thread.sleep(100)
        if (reason != null) throw Stopped()
    }
}

interface Reader : Closeable {
    val maxRead: Int
    fun stamp(): Stamp
    fun read(at: Long, buffer: ByteArray, start: Int, length: Int): Int
}

interface Destination : Closeable {
    val length: Long
    fun write(at: Long, data: ByteArray, size: Int)
    fun read(at: Long, data: ByteArray, size: Int): Int
    fun sync()
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }

fun partCount(size: Long): Int = ((size + PART - 1) / PART).toInt()
fun partSize(index: Int, size: Long) = minOf(PART.toLong(), size - index.toLong() * PART).toInt()

data class Record(
    val remote: Remote,
    val stamp: Stamp,
    val sample: String,
    val uri: String,
    val pendingName: String,
    val plan: Plan,
    val expected: String,
    val parts: Array<ByteArray?> = arrayOfNulls(partCount(stamp.size)),
    val profileId: String = ""
) {
    init {
        require(profileId.isEmpty() || profileId.matches(Regex("[a-f0-9-]{36}")))
        require(parts.size == partCount(stamp.size))
        require(sample.matches(Regex("[a-f0-9]{64}")))
        require(expected.isEmpty() || expected.matches(Regex("[a-f0-9]{64}")))
    }

    fun completed(): Long = parts.indices.sumOf { if (parts[it] != null) partSize(it, stamp.size).toLong() else 0L }
}
