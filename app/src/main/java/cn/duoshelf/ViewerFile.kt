package cn.duoshelf

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

/** No credentials or filesystem paths are put into another app's intent. */
internal data class ViewerFile(val item: Item, val local: File? = null,
                               val remote: Remote? = null, val profile: String? = null, val incoming: Uri? = null,
                               val capture: IncomingPreview? = null) {
    init {
        require(incoming == null || (incoming.scheme == ContentResolver.SCHEME_CONTENT &&
            local == null && remote == null && profile == null))
    }

    fun intent(context: Context, share: Boolean = false): Intent {
        check(incoming == null) // A grant to read someone else's file must never become our own grant.
        return OpenFiles.intent(context, item, local, remote, profile, share).apply {
            // VLC on TV can reopen its player from its service in a separate task.
            // Start the video in the player's task so it can reuse the same screen.
            if (!share && type?.startsWith("video/") == true && context is Screen && context.tv) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /** Keep provider subranges intact. Neither a regular file nor a seekable descriptor is guaranteed. */
    fun <T> readIncoming(app: Context, signal: CancellationSignal?, valid: () -> Boolean, read: (InputStream) -> T): T {
        val uri = requireNotNull(incoming)
        if (!valid()) throw Stopped()
        try {
            capture?.open()?.let { return it.use(read) }
            val asset = app.contentResolver.openAssetFileDescriptor(uri, "r", signal) ?: throw FileNotFoundException()
            return asset.use {
                asset.createInputStream().use { input ->
                    // CancellationSignal covers open, closing the stream also interrupts blocked pipe reads.
                    signal?.setOnCancelListener { runCatching { input.close() } }
                    try {
                        if (!valid() || signal?.isCanceled == true) throw Stopped()
                        read(input)
                    } finally {
                        signal?.setOnCancelListener(null)
                    }
                }
            }
        } catch (error: Exception) {
            if (error is Stopped || error is LocalFailure) throw error
            if (!valid() || signal?.isCanceled == true) throw Stopped()
            // Avoid surfacing a third-party provider's raw error message or URI.
            val reason = if (error is SecurityException || error is FileNotFoundException)
                R.string.file_access_expired else R.string.file_short_read
            throw LocalFailure(msg(reason), error)
        }
    }

    fun open(app: Context, valid: () -> Boolean = { true }, token: String? = null): ParcelFileDescriptor {
        local?.let { f ->
            val file = LocalFiles(app.volumes()).checked(f, false)
            if (!file.isFile || !valid()) throw FileNotFoundException()
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val id = profile ?: throw FileNotFoundException()
        val target = remote ?: throw FileNotFoundException()
        val connections = Connections(app)
        return openRemoteDescriptor(app, id, target, token, item.size) { connections.ready(id) && valid() }
    }

    fun favorite(): Favorite? {
        if (incoming != null) return null
        local?.let { return Favorite.Local(it) }
        val id = profile ?: return null
        val file = remote ?: return null
        return runCatching { Favorite.Network(Place.Share(id, file.share, file.path), false) }.getOrNull()
    }
}

/** Only an explicit Save action returns OK. An ordinary Back leaves the default canceled result. */
internal fun Screen.previewAction(file: ViewerFile) {
    if (file.incoming == null) openElsewhere(file, choose = true)
    else {
        setResult(Activity.RESULT_OK)
        finish()
    }
}

internal fun Screen.openElsewhere(file: ViewerFile, choose: Boolean = false, share: Boolean = false) {
    if (file.incoming != null) return
    val request = file.intent(this, share)
    val type = request.type.orEmpty()
    fun chooser(title: Int) {
        // A system chooser itself can resolve even if every matching activity is excluded.
        @Suppress("DEPRECATION")
        val targets = packageManager.queryIntentActivities(request, PackageManager.MATCH_DEFAULT_ONLY)
        if (targets.none {
            val activity = it.activityInfo ?: return@none false
            val permission = activity.permission
            activity.packageName != packageName && activity.exported &&
                (permission == null || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
        }) throw ActivityNotFoundException()
        startActivity(Intent.createChooser(request, msg(title)).putExtra(
            Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this, IncomingActivity::class.java))))
    }
    try {
        when {
            share -> chooser(R.string.share_files)
            choose -> chooser(R.string.open_with)
            // IncomingActivity does not handle media. Keep the default player and skip package queries.
            type.startsWith("video/") || type.startsWith("audio/") -> startActivity(request)
            Intent(request).setPackage(packageName).resolveActivity(packageManager) != null -> chooser(R.string.open_with)
            else -> startActivity(request)
        }
    } catch (_: ActivityNotFoundException) {
        if (share || choose) {
            toast(msg(R.string.no_apps))
            return
        }
        // Never silently hand a document to a catch-all handler.
        request.setDataAndType(request.data, alternativeType(type))
        try { chooser(R.string.choose_app) }
        catch (_: Exception) { toast(msg(R.string.no_app_type)) }
    } catch (_: Exception) {
        toast(msg(R.string.external_open_failed))
    }
}

internal fun isPdf(name: String) = name.endsWith(".pdf", ignoreCase = true)
internal fun ebookKind(name: String): String? = when (val type = name.substringAfterLast('.', "").uppercase()) {
    "EPUB", "MOBI", "AZW3" -> type
    else -> null
}
internal fun canPreviewDocument(name: String) =
    isPdf(name) || ebookKind(name) != null || TextPreview.supports(name) || OfficePreview.supports(name)

internal fun Screen.previewDocument(file: ViewerFile, asText: Boolean = false) {
    startActivity(if (isPdf(file.item.name)) PdfActivity.intent(this, file) else DocumentActivity.intent(this, file, asText))
}

internal fun openLabel(name: String) = when {
    isPdf(name) -> msg(R.string.preview_pdf)
    ebookKind(name) != null -> msg(R.string.read_book, ebookKind(name).orEmpty())
    isPicture(name) -> msg(R.string.view_image)
    OfficePreview.supports(name) -> msg(R.string.preview_document)
    HtmlPreview.supports(name) -> msg(R.string.preview_web)
    MarkdownPreview.supports(name) -> msg(R.string.preview_markdown)
    TextPreview.supports(name) && CodeSyntax.language(name) != null -> msg(R.string.preview_code)
    TextPreview.supports(name) -> msg(R.string.preview_text)
    ArchiveFormat.detect(name) != null -> msg(R.string.archive_open)
    else -> msg(R.string.open_file)
}

internal fun MainActivity.launchFile(tab: Tab, entry: Entry, share: Boolean = false, choose: Boolean = false,
                                     asText: Boolean = false) {
    val shortcut = entry.shortcut
    if (shortcut != null) {
        openShortcut(tab, shortcut, choose = choose, asText = asText)
        return
    }
    val at = tab.at
    val place = at as? Place.Share
    val profile = place?.let { book.profile(it.id) }
    fun target(row: Entry): ViewerFile? {
        row.file?.let { return ViewerFile(row.item, it) }
        if (place == null || profile == null || place.share.isEmpty()) return null
        return ViewerFile(row.item, remote = Remote(profile.server, place.share, child(place.path, row.item.name)),
            profile = profile.id)
    }
    val file = target(entry) ?: return
    if (!share && !choose && (asText || canPreviewDocument(file.item.name))) {
        previewDocument(file, asText)
    } else if (!share && !choose && isPicture(entry.item.name)) {
        // Keep a snapshot of the visible order. Do not fetch a folder again or pre-download neighbours.
        val pictures = if (at is Place.Share || at is Place.Device) {
            tab.rows.arranged(tab.order, tab.reverse, tab.query).asSequence()
                .filter { !it.item.folder && isPicture(it.item.name) }.mapNotNull(::target).toList()
        } else listOf(file)
        val index = pictures.indexOf(file)
        startActivity(if (index < 0) PhotoActivity.intent(this, listOf(file), 0)
            else PhotoActivity.intent(this, pictures, index))
    } else if (!share && !choose && ArchiveFormat.detect(file.item.name) != null) {
        archiveFile(tab, file)
    } else openElsewhere(file, choose, share)
}
