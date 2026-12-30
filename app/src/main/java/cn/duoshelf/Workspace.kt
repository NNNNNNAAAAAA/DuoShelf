package cn.duoshelf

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

internal enum class Category(private val titleId: Int, val icon: Glyph, vararg val extensions: String) {
    RECENT(R.string.recent_files, Glyph.CLOCK),
    PICTURES(R.string.pictures, Glyph.IMAGE, "jpg", "jpeg", "jpe", "jfif", "png", "webp", "heic", "heif", "avif", "gif", "bmp", "tiff"),
    VIDEO(R.string.video, Glyph.MOVIE, "mp4", "mkv", "avi", "mov", "m4v", "ts", "webm", "3gp", "mts", "m2ts", "wmv", "flv", "rmvb", "rm", "mpg", "mpeg", "vob"),
    AUDIO(R.string.audio, Glyph.MUSIC, "mp3", "m4a", "flac", "aac", "wav", "opus", "ogg", "ape", "m4b", "alac", "oga", "wma", "mka", "aiff", "aif", "dsf", "dff", "wv", "mid", "midi", "mp2", "adts"),
    DOCS(R.string.documents, Glyph.FILE, "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "markdown", "mdown", "mkd", "mkdn", "html", "htm", "xhtml", "epub", "azw3", "mobi", "csv", "rtf", "odt"),
    ARCHIVES(R.string.archives, Glyph.ARCHIVE, "zip", "rar", "tar", "7z", "tgz", "gz", "xz", "bz2", "iso"),
    PACKAGES(R.string.packages, Glyph.APPS, "apk", "apks", "xapk", "apkm");

    val title get() = msg(titleId)
}

internal data class Entry(
    val item: Item,
    val file: File? = null,
    val trash: Trashed? = null,
    // Shortcuts have no live directory listing. Never feed their cached display data to a transfer.
    val shortcut: Favorite? = null,
    val origin: String = ""
)
internal enum class Order(private val titleId: Int) {
    NAME(R.string.name), MODIFIED(R.string.modified), SIZE(R.string.size), EXT(R.string.type);

    val title get() = msg(titleId)
}

internal data class SortChoice(val order: Order, val reverse: Boolean = false)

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

internal data class Previous(val at: Place, val index: Int, val query: String, val focus: Int,
                             val position: DirectoryPosition? = null)
internal class Tab(start: Place = Place.Home, private val sorts: SortPreferences = SortPreferences()) {
    var at = start
        private set
    val history = ArrayDeque<Previous>()
    var rows = emptyList<Entry>()
    var loading = false
    var error = ""
    var protocol = ""
    var position: DirectoryPosition? = null
    var index = 0
    var focusIndex = 0
    var query = ""
    var searching = false
    var grid = false
    // A visible tab keeps its own choice, even if a different tab edits the same folder.
    var sorting = sorts.read(start)
    val order get() = sorting.order
    val reverse get() = sorting.reverse
    var generation = 0
    // A row refresh may finish while we fetch a remote favorite's current size.
    // Only a new action or leaving the tab should supersede the pending open.
    private var openingShortcut: Any? = null
    fun beginShortcut(): Any = Any().also { openingShortcut = it }
    fun cancelShortcut() { openingShortcut = null }
    fun finishShortcut(request: Any): Boolean {
        if (openingShortcut !== request) return false
        openingShortcut = null
        return at == Place.Favorites && !choosing
    }

    val selected = linkedSetOf<Entry>()
    var choosing = false
    fun chooseSort(next: Order) {
        val choice = SortChoice(next, next == order && !reverse)
        sorting = choice
        sorts.write(at, choice)
        index = 0
        focusIndex = 0
        position = null
    }

    fun enter(target: Place, remember: Boolean = true) {
        cancelShortcut()
        if (at != target && remember) history.addLast(Previous(at, index, query, focusIndex, position))
        if (at != target) sorting = sorts.read(target)
        at = target
        position = null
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

internal class Workspace(private val sorts: SortPreferences = SortPreferences()) {
    val tabs = mutableListOf(Tab(sorts = sorts))
    var current = tabs.first()
        set(value) {
            if (field !== value) field.cancelShortcut()
            field = value
        }
    var pair: Pair<Tab, Tab>? = null
    var clip: FileClip? by FileClipboard::value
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
        val n = Tab(at, sorts)
        tabs.add(n)
        current = n
        pair = null
        return n
    }
    fun close(tab: Tab) {
        if (pair?.let { it.first == tab || it.second == tab } == true) pair = null
        tabs.remove(tab)
        if (tabs.isEmpty()) tabs.add(Tab(sorts = sorts))
        if (current == tab) current = tabs.last()
    }
    fun dual() {
        if (pair != null) { pair = null; return }
        val other = tabs.lastOrNull { it != current } ?: Tab(sorts = sorts).also { tabs += it }
        pair = current to other
    }
}

internal fun File.entry(): Entry {
    val folder = isDirectory
    return Entry(Item(name, folder, if (folder) 0 else length(), lastModified()), this)
}

internal fun File.directoryEntry(): Entry {
    val info = try { android.system.Os.lstat(absolutePath) } catch (_: android.system.ErrnoException) { null }
    val folder = if (info != null) android.system.OsConstants.S_ISDIR(info.st_mode) else isDirectory
    return Entry(Item(name, folder, if (folder) 0 else info?.st_size ?: length(),
        lastModified(), fileId = info?.st_ino ?: 0L), this)
}

/** Metadata guards are checked again after a modal action or time spent on the clipboard.
 * They complement the stream and digest checks used during transfers. */
internal fun Item.checkLocal(file: File): File {
    val now = file.directoryEntry().item
    val changed = if (fileId != 0L) fileId != now.fileId || modified != now.modified && !folder
        else !folder && modified > 0L && modified / 1000 != now.modified / 1000
    if (!file.exists() || file.name != name || now.folder != folder || !folder && size != now.size || changed)
        throw LocalFailure(msg(R.string.item_changed_select))
    return file
}

internal fun Item.replacedBy(now: Item) = fileId != 0L && now.fileId != 0L && fileId != now.fileId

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
