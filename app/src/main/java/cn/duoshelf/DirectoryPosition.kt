package cn.duoshelf

/** A short, in-memory bookmark. It never keeps a View or an entire old listing alive. */
internal class DirectoryPosition private constructor(
    private val item: Item, private val neighbours: List<Item>, private val index: Int,
    val offset: Int
) {
    companion object {
        fun capture(shown: List<Entry>, index: Int, offset: Int): DirectoryPosition? {
            val item = shown.getOrNull(index)?.item ?: return null
            val stable = if (item.fileId != 0L && shown.any { it.item !== item && it.item.fileId == item.fileId })
                item.copy(fileId = 0L) else item
            // Prefer the next row, then the previous one, when a file vanishes.
            val nearby = (1..3).flatMap { listOfNotNull(shown.getOrNull(index + it)?.item,
                shown.getOrNull(index - it)?.item) }
            return DirectoryPosition(stable, nearby, index, offset)
        }
    }

    fun resolve(shown: List<Entry>): Int {
        if (shown.isEmpty()) return 0
        if (shown.getOrNull(index)?.item == item) return index
        fun byPath(old: Item) = shown.indexOfFirst { it.item.name == old.name && it.item.folder == old.folder }
        val exact = byPath(item)
        if (item.fileId != 0L && (exact < 0 || shown[exact].item.fileId != item.fileId)) {
            // Some servers return zero or the same number for every file. Avoid guessing
            // between hard links, or treating a recycled inode as a renamed, unrelated file.
            val same = shown.singleOrNull { it.item.fileId == item.fileId }?.item
            if (same != null && same.folder == item.folder && (item.folder ||
                    item.size == same.size && item.modified == same.modified)) return byPath(same)
        }
        if (exact >= 0) return exact
        for (next in neighbours) {
            val at = byPath(next)
            if (at >= 0) return at
        }
        return index.coerceAtMost(shown.lastIndex)
    }
}

internal fun Tab.replaceRows(next: List<Entry>) {
    rows = next
    if (selected.isEmpty()) return
    if (at !is Place.Device && at !is Place.Share) {
        selected.retainAll(next.toSet())
        return
    }
    // A destructive action must never silently follow a rename or a known replacement.
    val byName = next.associateBy { it.item.name }
    val retained = selected.mapNotNull { old ->
        byName[old.item.name]?.takeIf {
            it.item.folder == old.item.folder && it.item.fileId == old.item.fileId && !it.item.unsafe &&
                (at !is Place.Share || it.item == old.item ||
                    it.item.fileId != 0L && it.item.created == old.item.created && it.item.etag == old.item.etag)
        }
    }
    selected.clear()
    selected.addAll(retained)
}
