package cn.duoshelf

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import java.io.FileNotFoundException
import java.util.Base64

fun child(parent: String, name: String): String {
    require(validName(name))
    return if (parent.isEmpty()) name else parent + "\\" + name
}

internal data class DocumentKey(val mount: String, val path: String) {
    init {
        require(mount.matches(Regex("[a-z0-9-]{36}")))
        require(path.isEmpty() || path.split('\\').all(::validName))
    }
    fun encode(): String = mount + ":" +
        Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray(Charsets.UTF_8))
    fun contains(other: DocumentKey) = mount == other.mount && other.path.isNotEmpty() &&
        (path.isEmpty() || other.path.startsWith(path + "\\"))
    companion object {
        fun decode(key: String): DocumentKey {
            require(key.length <= 135_000)
            val path = Base64.getUrlDecoder().decode(key.substringAfter(':')).toString(Charsets.UTF_8)
            val result = DocumentKey(key.substringBefore(':'), path)
            require(result.encode() == key)
            return result
        }
    }
}

/** Android SAF mount. No kernel changes and no file writes on the server. */
class ShareDocuments : DocumentsProvider() {
    private val app get() = requireNotNull(context)
    private val book by lazy { Connections(app) }
    override fun onCreate() = true

    private val rootColumns = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
        Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES)
    private val fileColumns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: rootColumns)
        for (m in book.mounts()) {
            val p = book.profile(m.profile) ?: continue
            if (!book.ready(p.id)) continue
            cursor.newRow().add(Root.COLUMN_ROOT_ID, m.id)
                .add(Root.COLUMN_DOCUMENT_ID, DocumentKey(m.id, "").encode())
                .add(Root.COLUMN_TITLE, m.title)
                .add(Root.COLUMN_SUMMARY, p.name + " · " + msg(R.string.mount_summary))
                .add(Root.COLUMN_ICON, R.drawable.ic_launcher)
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_SUPPORTS_EJECT)
                .add(Root.COLUMN_MIME_TYPES, "*/*")
        }
        cursor.setNotificationUri(app.contentResolver, DocumentsContract.buildRootsUri(app.packageName + ".documents"))
        return cursor
    }

    override fun ejectRoot(rootId: String) { book.unmount(rootId) }
    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = runCatching {
        val parent = DocumentKey.decode(parentDocumentId)
        book.mounted(parent.mount) && parent.contains(DocumentKey.decode(documentId))
    }.getOrDefault(false)

    private fun resolve(id: String): Pair<Mount, DocumentKey> {
        val key = try { DocumentKey.decode(id) } catch (_: Exception) { throw FileNotFoundException() }
        val m = book.mounts().firstOrNull { it.id == key.mount && book.ready(it.profile) }
            ?: throw FileNotFoundException(msg(R.string.mount_unavailable))
        return m to key
    }

    private fun location(m: Mount, key: DocumentKey): String =
        listOf(m.path, key.path).filter(String::isNotEmpty).joinToString("\\")

    private fun MatrixCursor.addEntry(key: DocumentKey, item: Item) {
        newRow().add(Document.COLUMN_DOCUMENT_ID, key.encode())
            .add(Document.COLUMN_DISPLAY_NAME, item.name)
            .add(Document.COLUMN_MIME_TYPE, if (item.folder) Document.MIME_TYPE_DIR else mediaType(item.name))
            .add(Document.COLUMN_SIZE, if (item.folder) null else item.size)
            .add(Document.COLUMN_LAST_MODIFIED, item.modified.takeIf { it > 0 })
            .add(Document.COLUMN_FLAGS, 0)
    }

    private fun entries(m: Mount, path: String) = try {
        book.login(m.profile).use { Smb.list(it, m.share, path).items }
    } catch (e: Exception) { throw FileNotFoundException(e.explain()) }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val (m, key) = resolve(documentId)
        val cursor = MatrixCursor(projection ?: fileColumns)
        val item = if (key.path.isEmpty()) Item(m.title, true, 0, 0)
        else entries(m, location(m, key).substringBeforeLast('\\', "")).firstOrNull {
            it.name == key.path.substringAfterLast('\\')
        } ?: throw FileNotFoundException()
        cursor.addEntry(key, item)
        return cursor
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val (m, key) = resolve(parentDocumentId)
        val cursor = MatrixCursor(projection ?: fileColumns)
        for (item in entries(m, location(m, key))) {
            cursor.addEntry(key.copy(path = child(key.path, item.name)), item)
        }
        return cursor
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException(msg(R.string.mount_read_only))
        signal?.throwIfCanceled()
        val (m, key) = resolve(documentId)
        if (key.path.isEmpty()) throw FileNotFoundException()
        val profile = book.profile(m.profile) ?: throw FileNotFoundException()
        val remote = Remote(profile.server, m.share, location(m, key))
        return openRemoteDescriptor(app, profile.id, remote, "mount/" + m.id) { book.mounted(m.id) }
    }
}

/** Seekable, read-only descriptor. Credentials always stay in this process. */
internal fun openRemoteDescriptor(
    ctx: Context, profileId: String, remote: Remote, token: String?,
    listedSize: Long? = null, available: () -> Boolean
): ParcelFileDescriptor {
    val app = ctx.applicationContext
    if (!available()) throw FileNotFoundException(msg(R.string.file_access_expired))
    val known = listedSize?.takeIf { it >= 0 }
    val smb = remote.server.protocol == Protocol.SMB
    fun openSmb() = Connections(app).login(profileId).use { Smb.open(it, remote, playback = true) }
    val lease = if (smb && token != null && mediaType(remote.name).substringBefore('/') in setOf("video", "audio")) {
        PlaybackSessions.acquire(PlaybackKey(profileId, remote, token), available, ::openSmb)
    } else null
    // Also let non-media SMB documents survive long pauses, without reading ahead.
    val stream = lease?.stream ?: if (smb) SmbPlayback(available, ::openSmb, readAhead = false) else null
    var reader: Reader? = null
    var auth: Login? = null
    var actual = -1L
    val control = Control()

    fun connect(): Reader {
        if (!available()) throw ErrnoException("unmounted", OsConstants.ENODEV)
        reader?.let { return it }
        val login = Connections(app).login(profileId)
        var opened: Reader? = null
        try {
            opened = Network.open(login, remote)
            actual = opened.stamp().size
            if (known != null && actual != known) throw SourceChanged()
            if (!available()) throw ErrnoException("unmounted", OsConstants.ENODEV)
            auth = login
            reader = opened
            return opened
        } catch (e: Throwable) {
            runCatching { opened?.close() }
            login.close()
            throw e
        }
    }

    val released = java.util.concurrent.atomic.AtomicBoolean()
    fun closeSource() {
        if (!released.compareAndSet(false, true)) return
        if (lease != null) lease.close() else stream?.close()
        runCatching { reader?.close() }
        auth?.close()
    }

    // Android can run LOOKUP/GETATTR while vold is opening the AppFuse file.
    // Resolve unknown lengths (including document mounts) BEFORE entering that call.
    // Never log in, acquire a media lock or touch the network in onGetSize.
    val length = try {
        known ?: stream?.size() ?: run { connect(); actual }
    } catch (e: Throwable) {
        closeSource()
        if (e !is Exception) throw e
        throw FileNotFoundException(msg(R.string.remote_size_error)).apply { initCause(e) }
    }
    val handlerThread = HandlerThread("DuoShelf-reader")
    try {
        handlerThread.start()
        val handler = Handler(handlerThread.looper)
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize(): Long = length

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
                stream?.read(offset, size, data, length) ?: run {
                    val input = connect()
                    if (offset >= length) 0 else {
                        val n = minOf(length - offset, size.toLong(), data.size.toLong()).toInt()
                        input.fill(offset, data, n, control)
                        if (!available()) throw ErrnoException("unmounted", OsConstants.ENODEV)
                        n
                    }
                }
            } catch (_: Exception) {
                throw ErrnoException("read", OsConstants.EIO)
            }

            override fun onRelease() {
                // Let the kernel receive its reply before a possibly slow network close.
                if (!handler.post { closeSource() }) closeSource()
                handlerThread.quitSafely()
            }
        }
        return app.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
    } catch (e: Throwable) {
        handlerThread.quitSafely()
        closeSource()
        if (e !is Exception) throw e
        throw FileNotFoundException(msg(R.string.proxy_unsupported)).apply { initCause(e) }
    }
}
