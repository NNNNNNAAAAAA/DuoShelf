package cn.duoshelf

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as Columns
import android.system.Os
import android.util.AtomicFile
import android.webkit.MimeTypeMap
import java.io.File
import java.util.UUID

/** This app owns exactly one checkpoint and only mutates its own pending MediaStore row. */
class DownloadStore(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val manifest = AtomicFile(File(app.filesDir, "download.v1"))
    private val downloads: Uri get() {
        if (Build.VERSION.SDK_INT < 29) throw LocalFailure(msg(R.string.save_via_local))
        return MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }

    // Tasks and independent file-manager windows hold separate DownloadStore objects.
    private companion object { val gate = Any() }

    fun load(): Record? = synchronized(gate) {
        try {
            manifest.openRead().use(Checkpoint::decode)
        } catch (_: java.io.FileNotFoundException) {
            null
        } catch (e: Exception) {
            throw LocalFailure(msg(R.string.resume_unreadable), e)
        }
    }

    private fun requireCurrent(record: Record) {
        val active = load()
        if (active == null || active.uri != record.uri || active.pendingName != record.pendingName)
            throw LocalFailure(msg(R.string.task_changed))
    }

    fun save(record: Record) = synchronized(gate) {
        requireCurrent(record)
        write(record)
    }

    private fun write(record: Record) = storage {
        val stream = manifest.startWrite()
        try {
            Checkpoint.encode(record, stream)
            stream.fd.sync()
            manifest.finishWrite(stream)
        } catch (e: Throwable) {
            manifest.failWrite(stream)
            throw e
        }
    }

    fun forgetBroken() = synchronized(gate) {
        if (runCatching { load() }.isFailure) manifest.delete()
    }
    private inline fun <T> update(block: () -> T): T = synchronized(gate) { storage(block) }

    fun create(remote: Remote, stamp: Stamp, sample: String, plan: Plan, expected: String, folder: String = "", profileId: String = ""): Record = update {
        if (load() != null) throw LocalFailure(msg(R.string.unfinished_download))
        checkSpace(stamp.size, folder)
        val pendingName = "duoshelf-" + UUID.randomUUID().toString() + ".part"
        if (folder.isNotEmpty()) {
            if (!app.canManage()) throw LocalFailure(msg(R.string.grant_storage_first))
            val parent = LocalFiles(app.volumes()).checked(File(folder))
            if (Build.VERSION.SDK_INT < 29 && parent == File(app.volumes().first().root, Environment.DIRECTORY_DOWNLOADS) &&
                !parent.exists() && !parent.mkdir()) throw LocalFailure(msg(R.string.create_download_folder))
            val file = File(parent, pendingName)
            if (!file.createNewFile()) throw LocalFailure(msg(R.string.temp_create_failed))
            try {
                return@update Record(remote, stamp, sample, Uri.fromFile(file).toString(), pendingName, plan, expected, profileId = profileId).also(::write)
            } catch (e: Throwable) {
                file.delete()
                throw e
            }
        }
        if (Build.VERSION.SDK_INT < 29) throw LocalFailure(msg(R.string.save_via_local))
        val values = ContentValues().apply {
            put(Columns.DISPLAY_NAME, pendingName)
            put(Columns.MIME_TYPE, "application/octet-stream")
            put(Columns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/")
            put(Columns.IS_PENDING, 1)
        }
        val uri = resolver.insert(downloads, values) ?: throw LocalFailure(msg(R.string.temp_download_failed))
        try {
            Record(remote, stamp, sample, uri.toString(), pendingName, plan, expected, profileId = profileId).also(::write)
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    fun checkSpace(remaining: Long, folder: String = "") {
        val free = (if (folder.isEmpty()) Environment.getExternalStorageDirectory() else File(folder)).usableSpace
        if (free > 0 && free < remaining + 16L * MIB) {
            throw LocalFailure(msg(R.string.space_needed, formatSize(remaining), formatSize(free)))
        }
    }

    private fun direct(record: Record): File? {
        val uri = Uri.parse(record.uri)
        if (uri.scheme != "file") return null
        if (!app.canManage()) throw LocalFailure(msg(R.string.folder_needs_permission))
        val file = LocalFiles(app.volumes()).checked(File(requireNotNull(uri.path)), false)
        require(file.name == record.pendingName && file.name.matches(LocalFiles.temporary))
        return file
    }

    private fun checkedUri(record: Record): Uri {
        val uri = Uri.parse(record.uri)
        require(ContentUris.withAppendedId(downloads, ContentUris.parseId(uri)) == uri)
        require(record.pendingName.matches(LocalFiles.temporary))
        return uri
    }

    private fun isOwnedPending(record: Record): Boolean {
        val uri = checkedUri(record)
        if (Build.VERSION.SDK_INT < 29) throw LocalFailure(msg(R.string.system_download_unsupported))
        val columns = arrayOf(Columns.DISPLAY_NAME, Columns.IS_PENDING, Columns.OWNER_PACKAGE_NAME)
        return resolver.query(uri, columns, null, null, null)?.use {
            it.moveToFirst() && it.getInt(1) == 1 && it.getString(0) == record.pendingName &&
                it.getString(2) == app.packageName
        } ?: throw LocalFailure(msg(R.string.temp_query_failed))
    }

    fun open(record: Record): Destination = storage {
        direct(record)?.let { file ->
            if (!file.isFile) throw LocalFailure(msg(R.string.temp_missing))
            return@storage AndroidDestination(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE))
        }
        if (!isOwnedPending(record)) throw LocalFailure(msg(R.string.resume_expired))
        val pfd = resolver.openFileDescriptor(checkedUri(record), "rw")
            ?: throw LocalFailure(msg(R.string.temp_open_failed))
        AndroidDestination(pfd)
    }

    /** The system chooses a unique filename on publication. No existing destination is opened. */
    fun publish(record: Record): String = update {
        requireCurrent(record)
        direct(record)?.let { file ->
            val to = LocalFiles.unique(requireNotNull(file.parentFile), record.remote.name)
            java.nio.file.Files.move(file.toPath(), to.toPath())
            manifest.delete()
            runCatching { android.media.MediaScannerConnection.scanFile(app, arrayOf(to.path), null, null) }
            return@update to.name
        }
        val uri = checkedUri(record)
        if (!isOwnedPending(record)) throw LocalFailure(msg(R.string.temp_invalid))
        val name = record.remote.name
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        if (Build.VERSION.SDK_INT < 29) throw LocalFailure(msg(R.string.save_via_local))
        val values = ContentValues().apply {
            put(Columns.DISPLAY_NAME, name)
            put(Columns.MIME_TYPE, mime)
            put(Columns.IS_PENDING, 0)
            putNull(Columns.DATE_EXPIRES)
        }
        if (resolver.update(uri, values, null, null) != 1) throw LocalFailure(msg(R.string.download_publish_failed))
        manifest.delete()
        runCatching {
            resolver.query(uri, arrayOf(Columns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: name
    }

    fun discard(record: Record) = update {
        requireCurrent(record)
        val file = direct(record)
        if (file != null) {
            if (file.isFile && !file.delete()) throw LocalFailure(msg(R.string.temp_clean_failed))
        } else if (isOwnedPending(record)) {
            if (resolver.delete(checkedUri(record), null, null) != 1) throw LocalFailure(msg(R.string.temp_remove_failed))
        }
        manifest.delete()
    }
}

private class AndroidDestination(private val file: ParcelFileDescriptor) : Destination {
    private val fd = file.fileDescriptor
    override val length: Long get() = Os.fstat(fd).st_size
    override fun write(at: Long, data: ByteArray, size: Int) {
        var offset = 0
        while (offset < size) {
            val written = Os.pwrite(fd, data, offset, size - offset, at + offset)
            if (written <= 0) throw LocalFailure(msg(R.string.download_stalled))
            offset += written
        }
    }
    override fun read(at: Long, data: ByteArray, size: Int) = Os.pread(fd, data, 0, size, at)
    override fun sync() = Os.fsync(fd)
    override fun close() = file.close()
}
