package cn.duoshelf

/** Explicit deletion is separate from cleanup of a staged copy and from verified cut. */
internal interface DeleteTree : TransferTree {
    val deleteIdentity: String get() = scope
    fun checkFolder(path: String, expected: Item? = null)
    fun checkCandidate(item: Item) = Unit
    fun deleteOne(pick: Picked, check: () -> Unit)
}

/** Do not invalidate an ongoing transfer. Unrelated paths on the same connection remain usable. */
internal class DeleteTargets(storage: Storage, directory: String, items: List<Item>) {
    private val scope = requireNotNull(storage.profile).server.scope(storage.share)
    private val prefix = directory.lowercase() + "/"
    private val selected = items.mapTo(hashSetOf()) { it.name.lowercase() }

    internal fun overlaps(path: String): Boolean {
        val key = path.lowercase()
        if (prefix.startsWith("$key/")) return true
        return key.startsWith(prefix) && key.substring(prefix.length).substringBefore('/') in selected
    }

    private fun same(storage: Storage) = storage.profile?.server?.scope(storage.share) == scope

    fun contains(remote: Remote) = remote.server.scope(remote.share) == scope &&
        overlaps("/" + remote.path.replace('\\', '/'))

    fun inUse(request: TransferRequest): Boolean = when (request) {
        is Request -> contains(request.remote)
        is BatchRequest -> same(request.clip.source) && request.clip.items.any { overlaps(it.path) } ||
            same(request.destination) && request.clip.items.any { overlaps(joinPath(request.folder, it.item.name)) }
    }
}

internal fun changedSelection(): Nothing = throw RemoteProblem(msg(R.string.delete_changed))

/** One immutable inventory for one confirmation. Never include a later arrival in a retry. */
internal class RemoteDelete private constructor(
    private val identity: String,
    private val parent: String,
    val roots: List<Item>,
    private val entries: Map<String, Item>
) {
    val total get() = entries.size
    val folders = entries.values.count { it.folder }
    val hidden = entries.values.count { it.hidden || it.name.startsWith('.') }
    val bytes = entries.values.fold(0L) { total, item ->
        require(item.folder || item.size <= Long.MAX_VALUE - total) { msg(R.string.delete_size_limit) }
        if (item.folder) total else total + item.size
    }

    companion object {
        private fun safeName(name: String) {
            require(validName(name) && name.isNotBlank() && name.none {
                it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' || it in "\u007f\u2028\u2029"
            }) { msg(R.string.delete_unsafe_path) }
            require(!name.startsWith(".duoshelf-stage-", true) && !LocalFiles.temporary.matches(name) &&
                !name.equals(LocalFiles.TRASH, true)) { msg(R.string.delete_protected) }
        }

        private fun checkPath(tree: DeleteTree, path: String, check: () -> Unit,
                              expected: Map<String, Item> = emptyMap()) {
            if (path.isEmpty()) return
            require(path.startsWith('/')) { msg(R.string.invalid_directory_path) }
            var part = ""
            for (name in path.drop(1).split('/')) {
                safeName(name)
                check()
                part = joinPath(part, name)
                tree.checkFolder(part, expected[part])
            }
        }

        fun inspect(tree: DeleteTree, parent: String, selected: List<Item>,
                    check: () -> Unit = {}): RemoteDelete {
            require(selected.isNotEmpty()) { msg(R.string.select_to_delete) }
            val roots = selected.toList()
            require(roots.map { it.name }.toSet().size == roots.size) { msg(R.string.selection_duplicates) }
            check()
            checkPath(tree, parent, check)
            val actual = tree.children(parent).groupBy { it.name }
            val found = linkedMapOf<String, Item>()
            var pathSize = 0L
            fun visit(dir: String, item: Item, depth: Int) {
                check()
                safeName(item.name)
                require(!item.unsafe) { msg(R.string.delete_special) }
                require(item.folder || item.size >= 0) { msg(R.string.delete_unknown_length) }
                tree.checkCandidate(item)
                val path = joinPath(dir, item.name)
                pathSize += path.length
                require(depth <= 64 && found.size < 50_000 && pathSize < 8_000_000) {
                    msg(R.string.delete_too_many)
                }
                if (found.put(path, item) != null) changedSelection()
                if (item.folder) {
                    tree.checkFolder(path, item)
                    for (child in tree.children(path)) visit(path, child, depth + 1)
                }
            }
            for (item in roots) {
                if (actual[item.name]?.singleOrNull() != item) changedSelection()
                visit(parent, item, 0)
            }
            return RemoteDelete(tree.deleteIdentity, parent, roots, found)
        }
    }

    /** Re-check the whole batch before the first change. Work bottom-up, without recursive DELETE. */
    fun execute(tree: DeleteTree, check: () -> Unit = {}, deleting: (Picked) -> Unit = {},
                removed: (Picked) -> Unit = {}) {
        if (tree.deleteIdentity != identity) changedSelection()
        if (inspect(tree, parent, roots, check).entries != entries) changedSelection()
        for ((path, item) in entries.entries.toList().asReversed()) {
            check()
            val pick = Picked(path, item)
            deleting(pick)
            checkPath(tree, path.parentPath(), check, entries)
            if (item.folder) {
                tree.checkFolder(path, item)
                if (tree.children(path).isNotEmpty()) changedSelection()
            }
            check()
            tree.deleteOne(pick, check)
            removed(pick)
        }
    }
}
