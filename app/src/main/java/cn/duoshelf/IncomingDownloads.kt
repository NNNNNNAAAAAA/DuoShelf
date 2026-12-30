package cn.duoshelf

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as Columns
import java.io.OutputStream
import java.util.UUID

/** Flat, write-only destination except for TreeCopy's read-back of this request's own pending rows. */
@android.annotation.TargetApi(29)
internal class IncomingDownloads(app: Context) : TransferTree {
    private data class Pending(val uri: Uri, val name: String, val size: Long)

    override val scope = "incoming-downloads"
    private val resolver = app.contentResolver
    private val owner = app.packageName
    private val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val space = DownloadStore(app)
    private val pending = mutableMapOf<String, Pending>()
    private val stage = Regex("/\\.duoshelf-stage-[a-f0-9-]{36}")
    private val guard = "${Columns.IS_PENDING}=1 AND ${Columns.OWNER_PACKAGE_NAME}=? AND ${Columns.DISPLAY_NAME}=?"
    private fun Pending.args() = arrayOf(owner, name)
    private var count = 0
    var savedName: String? = null
        private set

    override fun children(folder: String): List<Item> {
        require(folder.isEmpty()) { msg(R.string.invalid_name) }
        // MediaStore resolves collisions with existing downloads without listing other apps' files.
        return emptyList()
    }

    override fun mkdir(path: String) { throw LocalFailure(msg(R.string.regular_files_only)) }

    private fun checked(path: String): Pending = storage {
        val row = pending[path] ?: throw LocalFailure(msg(R.string.temp_missing))
        val owned = resolver.query(row.uri, arrayOf(Columns.DISPLAY_NAME), guard, row.args(), null)
            ?.use { it.moveToFirst() } ?: throw LocalFailure(msg(R.string.temp_query_failed))
        if (!owned) throw LocalFailure(msg(R.string.temp_invalid))
        row
    }

    override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
        require(stage.matches(path) && path !in pending) { msg(R.string.invalid_name) }
        require(length in 0..MAX_PARTS.toLong() * PART) { msg(R.string.unknown_or_large) }
        space.checkSpace(length)
        val name = "duoshelf-" + UUID.randomUUID() + ".part"
        val values = ContentValues().apply {
            put(Columns.DISPLAY_NAME, name)
            put(Columns.MIME_TYPE, "application/octet-stream")
            put(Columns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/")
            put(Columns.IS_PENDING, 1)
        }
        val uri = storage { resolver.insert(downloads, values) } ?: throw LocalFailure(msg(R.string.temp_download_failed))
        require(ContentUris.withAppendedId(downloads, ContentUris.parseId(uri)) == uri) { msg(R.string.temp_invalid) }
        pending[path] = Pending(uri, name, length)
        count++
        if (count > 1) savedName = null
        try {
            created()
            val row = checked(path)
            val fd = storage { resolver.openFileDescriptor(row.uri, "w") } ?: throw LocalFailure(msg(R.string.temp_open_failed))
            ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
                content(output)
                storage { output.fd.sync() }
            }
        } catch (e: Throwable) {
            try { discard(path) } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            throw e
        }
    }

    override fun reader(path: String): Reader {
        val row = checked(path)
        val stream = storage { resolver.openInputStream(row.uri) } ?: throw LocalFailure(msg(R.string.temp_open_failed))
        return IncomingStream(stream, row.size)
    }

    override fun rename(path: String, to: String, directory: Boolean) {
        require(!directory && to == "/" + to.leaf()) { msg(R.string.invalid_name) }
        val name = safeIncomingName(to.leaf())
        val row = checked(path)
        val values = ContentValues().apply {
            put(Columns.DISPLAY_NAME, name)
            put(Columns.MIME_TYPE, mediaType(name))
            put(Columns.IS_PENDING, 0)
            putNull(Columns.DATE_EXPIRES)
        }
        if (storage { resolver.update(row.uri, values, guard, row.args()) } != 1)
            throw LocalFailure(msg(R.string.download_publish_failed))
        pending.remove(path)
        if (count == 1) savedName = runCatching {
            resolver.query(row.uri, arrayOf(Columns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: name
    }

    private fun discard(path: String) {
        val row = pending[path] ?: return
        // Match ownership, pending state and our random name in the mutation itself.
        if (storage { resolver.delete(row.uri, guard, row.args()) } != 1)
            throw LocalFailure(msg(R.string.temp_remove_failed))
        pending.remove(path)
    }

    override fun remove(path: String, directory: Boolean, expected: Proof?, control: Control) {
        require(!directory && expected == null && stage.matches(path)) { msg(R.string.temp_invalid) }
        discard(path)
    }

    override fun close() {
        for (path in pending.keys.toList()) runCatching { discard(path) }
    }
}
