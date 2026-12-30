package cn.duoshelf

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/** Optional, process-local app environment for isolated device checks. */
internal interface PrivateStorage {
    val privateVolume: File?
    val television: Boolean
}

fun Context.volumes(): List<Volume> {
    (applicationContext as? PrivateStorage)?.privateVolume?.let { return listOf(Volume(msg(R.string.internal_storage), it)) }
    val primary = Volume(msg(R.string.internal_storage), Environment.getExternalStorageDirectory())
    if (Build.VERSION.SDK_INT < 30) return listOf(primary)
    return listOf(primary) + getSystemService(StorageManager::class.java).storageVolumes.mapNotNull {
        val dir = it.directory
        if (it.isPrimary || dir == null || it.state !in setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY))
            null else Volume(it.getDescription(this), dir)
    }
}

fun Context.canManage(): Boolean {
    if ((applicationContext as? PrivateStorage)?.privateVolume != null) return true
    return if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
    else checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}

/** Narrow, temporary, per-file read grants for ACTION_VIEW and ACTION_SEND. */
class OpenFiles : ContentProvider() {
    companion object {
        private val handles = linkedMapOf<String, ViewerFile>()

        internal fun revoke(profile: String) = synchronized(handles) {
            handles.entries.removeAll { it.value.profile == profile }
            PlaybackSessions.revokeProfile(profile)
        }

        fun intent(context: Context, item: Item, file: File? = null, remote: Remote? = null,
                   profile: String? = null, share: Boolean = false): Intent {
            val token = UUID.randomUUID().toString()
            synchronized(handles) {
                if (handles.size >= 64) {
                    val expired = handles.keys.first()
                    handles.remove(expired)
                    PlaybackSessions.revokeToken(expired)
                }
                handles[token] = ViewerFile(item, file, remote, profile)
            }
            val uri = Uri.Builder().scheme("content").authority(context.packageName + ".open")
                .appendPath(token).appendPath(item.name).build()
            val mime = mediaType(item.name)
            val action = if (share) Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri(msg(R.string.file), uri)
            } else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            if (action.clipData == null) action.clipData = android.content.ClipData.newRawUri(msg(R.string.file), uri)
            return action.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    override fun onCreate() = true
    private fun resolve(uri: Uri): ViewerFile {
        val segments = uri.pathSegments
        if (segments.size != 2) throw FileNotFoundException()
        return synchronized(handles) { handles[segments[0]]?.takeIf { it.item.name == segments[1] } }
            ?: throw FileNotFoundException(msg(R.string.file_access_expired))
    }
    override fun getType(uri: Uri) = mediaType(resolve(uri).item.name)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val info = resolve(uri).item
        val cursor = MatrixCursor(projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        cursor.addRow(cursor.columnNames.map { column ->
            when (column) {
                OpenableColumns.DISPLAY_NAME, "title" -> info.name
                OpenableColumns.SIZE -> info.size
                "mime_type" -> mediaType(info.name)
                "date_modified" -> info.modified / 1000
                else -> null
            }
        })
        return cursor
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException(msg(R.string.read_only))
        val app = requireNotNull(context)
        val item = resolve(uri)
        return item.open(app, valid = { runCatching { resolve(uri) === item }.getOrDefault(false) },
            token = uri.pathSegments.first())
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
}
