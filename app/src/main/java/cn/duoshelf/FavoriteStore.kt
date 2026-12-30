package cn.duoshelf

import android.content.Context
import java.io.File

/** A remote path is meaningful only within its saved connection and share. */
internal sealed interface Favorite {
    data class Local(val file: File) : Favorite
    data class Network(val target: Place.Share, val folder: Boolean) : Favorite {
        init {
            require(validName(target.id) && validName(target.share))
            require(if (target.path.isEmpty()) folder else target.path.split('\\').all(::validName))
        }

        fun belongsTo(p: Profile): Boolean {
            if (target.id != p.id) return false
            if (p.isSmb) return true
            return target.share == p.firstShare && (p.firstFolder.isEmpty() ||
                target.path == p.firstFolder || target.path.startsWith(p.firstFolder + "\\"))
        }

        // All four fields exclude control characters. No host, password or file contents.
        fun encode() = listOf(if (folder) "D" else "F", target.id, target.share, target.path).joinToString("\n")

        companion object {
            fun parse(value: String): Network? = runCatching {
                val parts = value.split('\n', limit = 4)
                require(parts.size == 4 && parts[0] in setOf("D", "F"))
                Network(Place.Share(parts[1], parts[2], parts[3]), parts[0] == "D")
            }.getOrNull()
        }
    }
}

/** Follow verified in-app renames, including descendants but never similar sibling names. */
internal fun Favorite.renamed(before: Favorite, newName: String): Favorite {
    if (this is Favorite.Local && before is Favorite.Local) {
        val old = before.file.toPath()
        val path = file.toPath()
        if (path.startsWith(old)) return Favorite.Local(old.resolveSibling(newName).resolve(old.relativize(path)).toFile())
    }
    if (this is Favorite.Network && before is Favorite.Network) {
        val old = before.target
        if (old.id == target.id && old.share == target.share && old.path.isNotEmpty() &&
            (old.path == target.path || before.folder && target.path.startsWith(old.path + "\\"))) {
            val renamed = child(old.path.substringBeforeLast('\\', ""), newName)
            return copy(target = target.copy(path = renamed + target.path.removePrefix(old.path)))
        }
    }
    return this
}

internal fun Place.favorite(entry: Entry? = null): Favorite? {
    if (entry?.trash != null) return null
    entry?.shortcut?.let { return it }
    entry?.file?.let { return Favorite.Local(it) }
    return when (this) {
        is Place.Device -> if (entry == null) Favorite.Local(folder) else null
        is Place.Share -> when {
            entry == null -> if (share.isEmpty()) null else Favorite.Network(this, true)
            share.isEmpty() -> if (entry.item.folder) Favorite.Network(copy(share = entry.item.name), true) else null
            else -> Favorite.Network(copy(path = child(path, entry.item.name)), entry.item.folder)
        }
        else -> null
    }
}

/** Keep the original local path set readable by older versions. Serialize edits across windows. */
internal class FavoriteStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("manager", Context.MODE_PRIVATE)

    companion object {
        private const val LOCAL = "favorites"
        private const val NETWORK = "network_favorites_v1"
        @Volatile var revision = 0L
            private set
    }

    private var version = -1L
    private var saved = emptySet<Favorite>()

    fun snapshot(): Set<Favorite> = synchronized(Companion) {
        if (version != revision) {
            saved = buildSet {
                prefs.getStringSet(LOCAL, null).orEmpty().filter { it.startsWith('/') }
                    .forEach { add(Favorite.Local(File(it))) }
                prefs.getStringSet(NETWORK, null).orEmpty().mapNotNullTo(this) { Favorite.Network.parse(it) }
            }
            version = revision
        }
        saved
    }

    private fun edit(change: MutableSet<Favorite>.() -> Unit) = synchronized(Companion) {
        val before = snapshot()
        val after = before.toMutableSet().apply(change)
        if (before != after) {
            val files = mutableSetOf<String>()
            val paths = mutableSetOf<String>()
            for (item in after) when (item) {
                is Favorite.Local -> files += item.file.absolutePath
                is Favorite.Network -> paths += item.encode()
            }
            prefs.edit().putStringSet(LOCAL, files).putStringSet(NETWORK, paths).apply()
            revision++
        }
    }

    fun set(items: Collection<Favorite>, add: Boolean) = edit {
        if (add) {
            val targets = items.filterIsInstance<Favorite.Network>().mapTo(hashSetOf()) { it.target }
            removeAll { it is Favorite.Network && it.target in targets }
            addAll(items)
        } else removeAll(items.toSet())
    }

    fun rename(before: Favorite, name: String) = edit {
        val moved = map { it.renamed(before, name) }
        clear()
        addAll(moved)
    }

    fun prune(id: String, keep: Profile? = null) = edit {
        removeAll { it is Favorite.Network && it.target.id == id && (keep == null || !it.belongsTo(keep)) }
    }
}
