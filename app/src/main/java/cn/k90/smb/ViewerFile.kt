package cn.k90.smb

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** No credentials or filesystem paths are put into another app's intent. */
internal data class ViewerFile(val item: Item, val local: File? = null,
                               val remote: Remote? = null, val profile: String? = null) {
    fun intent(context: Context, share: Boolean = false) =
        OpenFiles.intent(context, item, local, remote, profile, share).apply {
            // VLC on TV can reopen its player from its service in a separate task.
            // Start the video in the player's task so it can reuse the same screen.
            if (!share && type?.startsWith("video/") == true && context is Screen && context.tv) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
        local?.let { return Favorite.Local(it) }
        val id = profile ?: return null
        val file = remote ?: return null
        return runCatching { Favorite.Network(Place.Share(id, file.share, file.path), false) }.getOrNull()
    }
}

internal fun Screen.openElsewhere(file: ViewerFile, choose: Boolean = false, share: Boolean = false) {
    val request = file.intent(this, share)
    try {
        when {
            share -> startActivity(Intent.createChooser(request, "分享文件"))
            choose -> startActivity(Intent.createChooser(request, "打开方式"))
            else -> startActivity(request)
        }
    } catch (_: ActivityNotFoundException) {
        if (share || choose) {
            toast("没有可用的应用")
            return
        }
        // Never silently hand a document to a catch-all handler.
        val type = alternativeType(request.type.orEmpty())
        request.setDataAndType(request.data, type)
        try { startActivity(Intent.createChooser(request, "选择可打开此文件的应用")) }
        catch (_: Exception) { toast("没有可打开此类型文件的应用") }
    } catch (_: Exception) {
        toast("无法交给其他应用打开，请检查访问权限")
    }
}

internal fun isPdf(name: String) = name.endsWith(".pdf", ignoreCase = true)
internal fun isEpub(name: String) = name.endsWith(".epub", ignoreCase = true)
internal fun canPreviewDocument(name: String) =
    isPdf(name) || isEpub(name) || TextPreview.supports(name) || OfficePreview.supports(name)

internal fun Screen.previewDocument(file: ViewerFile) {
    startActivity(if (isPdf(file.item.name)) PdfActivity.intent(this, file) else DocumentActivity.intent(this, file))
}

internal fun openLabel(name: String) = when {
    isPdf(name) -> "预览 PDF"
    isEpub(name) -> "阅读 EPUB"
    isPicture(name) -> "查看图片"
    OfficePreview.supports(name) -> "预览文档"
    TextPreview.supports(name) -> "预览文本"
    ArchiveFormat.detect(name) != null -> "解压或查看清单"
    else -> "打开文件"
}

internal fun MainActivity.launchFile(tab: Tab, entry: Entry, share: Boolean = false, choose: Boolean = false,
                                     asText: Boolean = false) {
    val shortcut = entry.shortcut
    if (shortcut != null) {
        openShortcut(tab, shortcut, choose = choose)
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
        previewDocument(file)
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
