package cn.duoshelf

import java.io.File

internal enum class ArchiveFormat(val label: String, val suffix: String, val password: Boolean) {
    ZIP("ZIP", ".zip", true),
    SEVEN("7z", ".7z", true),
    TAR_GZ("TAR.GZ", ".tar.gz", false),
    TAR("TAR", ".tar", false),
    RAR("RAR", ".rar", true);

    companion object {
        private fun ending(name: String) = if (name.endsWith(".tgz", true)) ".tgz"
            else entries.firstOrNull { name.endsWith(it.suffix, true) }?.suffix
        fun detect(name: String): ArchiveFormat? = when (val end = ending(name)) {
            ".tgz" -> TAR_GZ
            else -> entries.firstOrNull { it.suffix == end }
        }
        fun stem(name: String) = name.dropLast(ending(name)?.length ?: 0).ifBlank { msg(R.string.extracted_files) }
    }
}

internal data class ArchiveListing(val count: Int, val size: Long, val names: List<String>, val locked: Boolean)

/** A single namespace for both explicit entries and implied parent directories. */
internal class ArchiveNames(private val capacity: Long = MAX_EXPANDED) {
    companion object {
        const val MAX_ENTRIES = 20_000
        const val MAX_EXPANDED = 1L shl 40
        fun part(value: String): String {
            LocalFiles.name(value)
            require(!value.endsWith('.') && !value.endsWith(' ') &&
                !value.equals(LocalFiles.TRASH, true) && !LocalFiles.temporary.matches(value.lowercase()) &&
                !value.startsWith(".duoshelf-stage-", true) && '\uFFFD' !in value &&
                value.none { it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) { msg(R.string.unsafe_name) }
            return value
        }

        // Keep a reserve for the OS, file metadata and in-progress writes.
        fun space(folder: File): Long = (folder.usableSpace - 16L * MIB).coerceAtLeast(0)
        fun limit(archive: File): Long = minOf(MAX_EXPANDED, 512L * MIB +
            archive.length().coerceAtMost(MAX_EXPANDED) * 256L)
    }

    private class Node(val name: String, val directory: Boolean, var explicit: Boolean) {
        val children by lazy(LazyThreadSafetyMode.NONE) { HashMap<String, Node>() }
    }
    private val root = Node("", true, false)
    private var paths = 0L
    private var nodes = 0
    var count = 0
        private set
    var total = 0L
        private set

    fun add(raw: String, directory: Boolean, size: Long): String {
        require(raw.length in 1..2048 && '\\' !in raw && !raw.startsWith('/')) { msg(R.string.archive_path_invalid) }
        val value = if (directory) raw.removeSuffix("/") else raw
        val parts = value.split('/')
        paths += value.length
        require(++count <= MAX_ENTRIES && parts.size <= 64 && paths <= 4_000_000L) { msg(R.string.too_many_entries) }
        require(size in 0..(MAX_EXPANDED - total) && (!directory || size == 0L)) { msg(R.string.invalid_size) }
        total += size
        require(total <= capacity) { msg(R.string.extract_too_large) }
        var parent = root
        for ((i, segment) in parts.withIndex()) {
            val name = part(segment)
            val last = i == parts.lastIndex
            val folder = !last || directory
            val node = parent.children.getOrPut(name.lowercase()) {
                require(++nodes <= MAX_ENTRIES * 2) { msg(R.string.archive_many_folders) }
                Node(name, folder, false)
            }
            require(node.name == name && node.directory == folder && !(last && node.explicit)) {
                msg(R.string.archive_name_conflict)
            }
            if (last) node.explicit = true
            parent = node
        }
        return value
    }
}
