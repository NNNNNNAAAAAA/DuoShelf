package cn.k90.smb

import android.content.Context
import android.provider.MediaStore
import java.io.File

internal sealed interface Place {
    data object Home : Place
    data object NetworkHome : Place
    data object Transfers : Place
    data object Bin : Place
    data object Favorites : Place
    data class Device(val folder: File) : Place
    data class Kind(val type: Category) : Place
    data class Share(val id: String, val share: String, val path: String) : Place
}

/** Ordered nearest first. Never walk above a storage volume or a configured DAV/SFTP base. */
internal fun Place.parents(volume: Volume? = null, profile: Profile? = null): List<Place> = buildList {
    when (val current = this@parents) {
        is Place.Device -> {
            val root = volume?.root ?: return@buildList
            if (current.folder.toPath().normalize().toFile() != current.folder ||
                !current.folder.toPath().startsWith(root.toPath())) return@buildList
            var dir = current.folder
            while (dir != root) {
                dir = dir.parentFile ?: return@buildList
                add(Place.Device(dir))
            }
        }
        is Place.Share -> {
            if (profile == null || profile.id != current.id || current.share.isEmpty()) return@buildList
            val base = if (profile.isSmb) "" else profile.firstFolder
            var dir = current.path
            if (base.isNotEmpty() && dir != base && !dir.startsWith("$base\\")) return@buildList
            while (dir != base) {
                dir = dir.substringBeforeLast('\\', "")
                add(current.copy(path = dir))
            }
            if (profile.isSmb) add(Place.Share(current.id, "", ""))
        }
        else -> Unit
    }
}

internal enum class Category(val title: String, val icon: Glyph, vararg val extensions: String) {
    RECENT("最近文件", Glyph.CLOCK),
    PICTURES("图片", Glyph.IMAGE, "jpg", "jpeg", "png", "webp", "heic", "gif", "avif", "bmp", "tiff"),
    VIDEO("视频", Glyph.MOVIE, "mkv", "avi", "mp4", "webm", "mov", "m4v", "flv", "ts", "m2ts", "wmv"),
    AUDIO("音频", Glyph.MUSIC, "flac", "wav", "opus", "m4a", "aac", "mp3", "ogg", "ape", "dsf", "dff"),
    DOCS("文档", Glyph.FILE, "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "epub", "csv", "rtf", "odt"),
    ARCHIVES("压缩包", Glyph.ARCHIVE, "zip", "rar", "tar", "7z", "gz", "xz", "bz2", "iso"),
    PACKAGES("安装包", Glyph.APPS, "apk", "apks", "xapk", "apkm")
}

internal data class Entry(val item: Item, val file: File? = null, val trash: Trashed? = null)
internal enum class Order(val title: String) { NAME("名称"), MODIFIED("时间"), SIZE("大小"), EXT("类型") }

internal fun List<Entry>.arranged(order: Order, reverse: Boolean, query: String): List<Entry> {
    val criteria: Comparator<Entry> = when (order) {
        Order.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.item.name }
        Order.MODIFIED -> compareByDescending { it.item.modified }
        Order.SIZE -> compareByDescending { it.item.size }
        Order.EXT -> compareBy { it.item.name.substringAfterLast('.', "").lowercase() }
    }
    val directed = if (reverse) criteria.reversed() else criteria
    val current = if (query.isBlank()) this else filter { it.item.name.contains(query.trim(), true) }
    return current.sortedWith(compareByDescending<Entry> { it.item.folder }.then(directed)
        .thenBy(String.CASE_INSENSITIVE_ORDER) { it.item.name })
}

internal data class Previous(val at: Place, val index: Int, val query: String, val focus: Int)
internal class Tab(start: Place = Place.Home) {
    var at = start
    val history = ArrayDeque<Previous>()
    var rows = emptyList<Entry>()
    var loading = false
    var error = ""
    var protocol = ""
    var index = 0
    var focusIndex = 0
    var query = ""
    var searching = false
    var grid = false
    var order = Order.NAME
    var reverse = false
    var generation = 0
    val selected = mutableSetOf<File>()
    var choosing = false
    fun enter(target: Place, remember: Boolean = true) {
        if (target is Place.Kind && target.type == Category.RECENT && at != target) {
            order = Order.MODIFIED
            reverse = false
        }
        if (at != target && remember) history.addLast(Previous(at, index, query, focusIndex))
        at = target
        index = 0
        focusIndex = 0
        query = ""
        searching = false
        choosing = false
        selected.clear()
        error = ""
        protocol = ""
        rows = emptyList()
        loading = false
        generation++
    }
}

internal data class LocalClip(val files: List<File>, val move: Boolean)
internal data class RemoteClip(val profileId: String, val remote: Remote, val size: Long)

internal class Workspace {
    val tabs = mutableListOf(Tab())
    var current = tabs.first()
    var pair: Pair<Tab, Tab>? = null
    var cut: LocalClip? by FileClipboard::local
    var download: RemoteClip? by FileClipboard::remote
    var pending: Record? = null
    var broken = false
    var permissionTarget: Place? = null
    var redraw: (() -> Unit)? = null
    var localProgress: String? by FileClipboard::progress
    var stopped: Boolean by FileClipboard::stopped

    fun visible(): List<Tab> = pair?.let { listOf(it.first, it.second) } ?: listOf(current)
    fun select(tab: Tab) {
        if (tab !in visible()) pair = null
        current = tab
    }
    fun newTab(at: Place = Place.Home): Tab {
        val n = Tab(at)
        tabs.add(n)
        current = n
        pair = null
        return n
    }
    fun close(tab: Tab) {
        if (pair?.let { it.first == tab || it.second == tab } == true) pair = null
        tabs.remove(tab)
        if (tabs.isEmpty()) tabs.add(Tab())
        if (current == tab) current = tabs.last()
    }
    fun dual() {
        if (pair != null) { pair = null; return }
        val other = tabs.lastOrNull { it != current } ?: Tab().also { tabs += it }
        pair = current to other
    }
}

internal fun File.entry(): Entry {
    val folder = isDirectory
    return Entry(Item(name, folder, if (folder) 0 else length(), lastModified()), this)
}

internal fun Context.categoryFiles(kind: Category, hidden: Boolean): List<Entry> {
    val recent = kind == Category.RECENT
    val isolated = (applicationContext as? PrivateStorage)?.privateVolume
    if (isolated != null) {
        return isolated.walkTopDown().onEnter { it.name != LocalFiles.TRASH }
            .filter { it.isFile && (recent || it.extension.lowercase() in kind.extensions) }
            .map { it.entry() }.toList().sortedByDescending { it.item.modified }
    }
    val media = MediaStore.Files.getContentUri("external")
    val type = when (kind) {
        Category.PICTURES -> MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
        Category.VIDEO -> MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
        Category.AUDIO -> MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO
        else -> null
    }
    val query = kind.extensions.joinToString(" OR ") { "_display_name LIKE ?" }
    val args = if (recent) null else kind.extensions.map { "%.$it" }.toTypedArray()
    val where = when {
        recent -> "mime_type IS NOT NULL AND _data IS NOT NULL"
        type != null -> "(media_type = $type OR $query)"
        else -> "($query)"
    }
    val fs = LocalFiles(volumes())
    val output = mutableListOf<Entry>()
    contentResolver.query(media, arrayOf("_data", "_size", "date_modified"), where, args,
        if (recent) "date_modified DESC" else null)?.use { cursor ->
        while ((!recent || output.size < 100) && cursor.moveToNext()) {
            val file = File(cursor.getString(0) ?: continue)
            if ((!hidden && file.path.contains("/.")) || LocalFiles.temporary.matches(file.name)) continue
            if (file.path.contains("/" + LocalFiles.TRASH + "/") || file.path.contains("/Android/data/") ||
                file.path.contains("/Android/obb/") || fs.volumes.none { file.toPath().startsWith(it.root.toPath()) }) continue
            output += Entry(Item(file.name, false, cursor.getLong(1), cursor.getLong(2) * 1000), file)
        }
    }
    return output
}
