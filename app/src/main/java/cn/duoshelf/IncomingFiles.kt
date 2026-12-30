package cn.duoshelf

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.CancellationSignal
import android.os.Process
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.InputStream
import java.util.concurrent.Executors

// The normal worker pool can itself be blocked on provider reads. Keep cancellation independent.
private val cancelProviderWork by lazy {
    Executors.newFixedThreadPool(2) { task -> Thread(task, "DuoShelf-cancel-provider").apply { isDaemon = true } }
}

internal fun CancellationSignal.cancelProvider() {
    cancelProviderWork.execute { runCatching { cancel() } }
}

internal const val MAX_INCOMING = 256
private const val MAX_URI_CHARS = 80 * KIB

/** Nothing supplied by a caller is a path, a destination, or a request to modify the source. */
internal class IncomingFile(val item: Item, val uri: Uri? = null, private val text: ByteArray? = null,
                            val previewName: String = item.name, groupSize: Int = 1) {
    val preview = IncomingPreview(item.size, minOf(MIB, 2 * MIB / groupSize))
    val textSample: String? get() = text?.let { String(it, 0, minOf(it.size, 1024), Charsets.UTF_8) }

    fun viewer(): ViewerFile? {
        val content = uri ?: return null
        if (!isPicture(previewName) && !canPreviewDocument(previewName)) return null
        return ViewerFile(item.copy(name = previewName), incoming = content, capture = preview)
    }

    fun open(app: Context, signal: CancellationSignal, reportLength: ((Long) -> Unit)? = null): InputStream {
        signal.throwIfCanceled()
        text?.let { return it.inputStream() }
        preview.open()?.let { return it }
        return try {
            val asset = app.contentResolver.openAssetFileDescriptor(requireNotNull(uri), "r", signal)
                ?: throw java.io.IOException()
            val input = try {
                reportLength?.invoke(asset.length)
                asset.createInputStream()
            } catch (e: Exception) {
                asset.close()
                throw e
            }
            signal.setOnCancelListener { runCatching { input.close() } }
            val cancellable = object : java.io.FilterInputStream(input) {
                override fun close() {
                    signal.setOnCancelListener(null)
                    try { super.close() } finally { asset.close() }
                }
            }
            preview.checked(cancellable) { !signal.isCanceled }
        } catch (e: LocalFailure) {
            throw e
        } catch (_: Exception) {
            throw LocalFailure(msg(R.string.incoming_access))
        }
    }
}

internal fun safeIncomingName(value: String): String {
    require(value.length <= 255 && value == value.trim() && !value.endsWith('.') &&
        !LocalFiles.temporary.matches(value.lowercase()) && !value.startsWith(".duoshelf-stage-", true) &&
        !value.equals(LocalFiles.TRASH, true) && value.none {
            it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' || it == '\u2028' || it == '\u2029'
        }) { msg(R.string.invalid_name) }
    return LocalFiles.name(value)
}

internal fun incomingExtension(mime: String): String? = when (mime.lowercase().substringBefore(';').trim()) {
    "text/x-markdown", "text/md" -> "md"
    "application/x-mobi" -> "mobi"
    "application/vnd.amazon.ebook" -> "azw3"
    "application/json" -> "json"
    "application/xml" -> "xml"
    "application/javascript" -> "js"
    "application/x-yaml", "application/yaml" -> "yaml"
    "application/zip" -> "zip"
    "application/x-7z-compressed" -> "7z"
    "application/x-rar-compressed", "application/vnd.rar" -> "rar"
    "application/gzip" -> "gz"
    "application/x-tar" -> "tar"
    else -> knownExtension(mime.lowercase().substringBefore(';').trim())
        ?: if (mime.startsWith("text/", true)) "txt" else null
}

/** Require a specific, existing grant even on phones where the manager can read shared storage. */
private fun Context.requireGrant(uri: Uri) {
    val authority = uri.encodedAuthority.orEmpty()
    require(uri.scheme == "content" && uri.isHierarchical && authority.length in 1..255 &&
        authority.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".-_" } &&
        !authority.startsWith("$packageName.", true) && !authority.equals(packageName, true) &&
        !uri.encodedPath.isNullOrEmpty() && uri.toString().length <= 8192)
    if (checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) !=
        PackageManager.PERMISSION_GRANTED) throw SecurityException()
}

@Suppress("DEPRECATION")
private fun Intent.sharedUris(): List<Uri> {
    if (action == Intent.ACTION_VIEW) return listOf(requireNotNull(data))
    val multiple = action == Intent.ACTION_SEND_MULTIPLE
    require(multiple || action == Intent.ACTION_SEND)
    val clip = clipData
    require((clip?.itemCount ?: 0) <= MAX_INCOMING)
    // EXTRA_STREAM is authoritative. A preview image or thumbnail in ClipData isn't another file.
    val files = when {
        hasExtra(Intent.EXTRA_STREAM) && multiple ->
            requireNotNull(getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)).also { require(it.isNotEmpty()) }
        hasExtra(Intent.EXTRA_STREAM) -> listOf(requireNotNull(getParcelableExtra<Uri>(Intent.EXTRA_STREAM)))
        clip != null -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        else -> listOfNotNull(data)
    }
    require(files.size <= MAX_INCOMING && (multiple || files.size <= 1))
    require(files.sumOf { it.toString().length.toLong() } <= MAX_URI_CHARS)
    return files.distinct()
}

internal fun Context.incomingFiles(request: Intent, signal: CancellationSignal): List<IncomingFile> {
    signal.throwIfCanceled()
    val files = request.sharedUris()
    if (files.isEmpty()) {
        require(request.action == Intent.ACTION_SEND && request.type?.startsWith("text/") == true)
        val plain = request.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: request.clipData?.let {
            if (it.itemCount == 1) it.getItemAt(0).text else null
        }
        require(plain != null && plain.length in 1..(256 * KIB))
        val bytes = plain.toString().toByteArray()
        return listOf(IncomingFile(Item(msg(R.string.incoming_text) + ".txt", false, bytes.size.toLong(), 0), text = bytes))
    }
    // Some senders use grantUriPermission() directly, without placing the flag on their intent.
    files.forEach { requireGrant(it) }
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    return files.mapIndexed { i, uri ->
        signal.throwIfCanceled()
        val type = contentResolver.getType(uri)?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: request.type.orEmpty()
        require(type != DocumentsContract.Document.MIME_TYPE_DIR)
        var label: String? = null
        var size = -1L
        contentResolver.query(uri, columns, null, null, null, signal)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) label = cursor.getString(nameIndex)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
            }
        }
        signal.throwIfCanceled()
        val extension = incomingExtension(type)
        val name = safeIncomingName(label?.takeIf { it.isNotBlank() }
            ?: (msg(R.string.incoming_file) + " " + (i + 1) + "." + (extension ?: "bin")))
        require(size in -1..(MAX_PARTS.toLong() * PART)) { msg(R.string.unknown_or_large) }
        val preview = when {
            isPicture(name) || canPreviewDocument(name) -> name
            extension != null && ('.' !in name || type.startsWith("text/") || name.endsWith(".bin", true)) -> "$name.$extension"
            else -> name
        }
        IncomingFile(Item(name, false, size, 0), uri, previewName = preview, groupSize = files.size)
    }
}
