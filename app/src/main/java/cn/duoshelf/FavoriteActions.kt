package cn.duoshelf

/** Reading the list is offline, including when a server is sleeping or logged out. */
internal fun MainActivity.favoriteRows(): List<Entry> {
    val storage = if (canManage()) files else null
    val profiles = book.profiles().associateBy { it.id }
    return favorites.snapshot().mapNotNull { item ->
        when (item) {
            is Favorite.Local -> {
                val file = item.file
                val local = storage?.let { fs ->
                    runCatching {
                        val checked = fs.checked(file)
                        if (!checked.exists()) return@runCatching null
                        val volume = fs.volume(checked)
                        if (checked == volume.root) {
                            return@runCatching Entry(Item(volume.name, true, 0, 0), shortcut = item, origin = msg(R.string.device_storage))
                        }
                        val parent = checked.parentFile?.relativeToOrNull(volume.root)?.path.orEmpty()
                        val source = if (parent.isEmpty()) volume.name
                            else volume.name + "  /  " + parent.replace("/", " / ")
                        checked.directoryEntry().copy(origin = source)
                    }.getOrNull()
                }
                local ?: Entry(Item(file.name, false, 0, 0), shortcut = item,
                    origin = if (storage == null) msg(R.string.favorite_access) else msg(R.string.favorite_unavailable))
            }
            is Favorite.Network -> {
                val at = item.target
                val profile = profiles[at.id]?.takeIf(item::belongsTo) ?: return@mapNotNull null
                val name = at.path.substringAfterLast('\\').ifEmpty { if (profile.isSmb) at.share else profile.name }
                val path = listOfNotNull(at.share.takeIf { profile.isSmb && at.path.isNotEmpty() },
                    at.path.substringBeforeLast('\\', "").takeIf { it.isNotEmpty() }).joinToString("\\")
                val protocol = when (profile.protocol) {
                    Protocol.DAVS -> "WebDAV HTTPS"
                    Protocol.DAV -> "WebDAV HTTP"
                    else -> profile.protocol.name
                }
                val source = (if (!book.ready(at.id)) msg(R.string.sign_in_needed) + " · " else "") + profile.name + " · " +
                    protocol + if (path.isEmpty()) "" else " / " + path.replace("\\", " / ")
                Entry(Item(name, item.folder, 0, 0), shortcut = item, origin = source)
            }
        }
    }
}

internal fun MainActivity.changeFavorites(tab: Tab, items: List<Favorite>, add: Boolean) {
    if (items.isEmpty()) { toast(msg(R.string.select_first)); return }
    if (add && items.filterIsInstance<Favorite.Network>().any { ref ->
            book.profile(ref.target.id)?.let(ref::belongsTo) != true
        }) { toast(msg(R.string.connection_changed_retry)); return }
    favorites.set(items, add)
    val multi = tab.choosing
    if (multi) {
        tab.selected.clear()
        tab.choosing = false
    }
    toast(if (add) msg(R.string.favorite_added) else msg(R.string.favorite_removed))
    syncFavorites(multi)
}

internal fun MainActivity.favoriteAction(tab: Tab, items: List<Favorite>, current: Boolean = false,
                                         offer: (String, () -> Unit) -> Unit) {
    if (items.isEmpty()) return
    val saved = favorites.snapshot()
    val add = items.any { it !in saved }
    val label = when {
        !add -> msg(R.string.remove_favorite)
        current -> msg(R.string.favorite_folder)
        else -> msg(R.string.add_favorite)
    }
    offer(label) { changeFavorites(tab, items, add) }
}

internal fun MainActivity.favoriteParent(entry: Entry): Place? {
    val item = entry.shortcut
    if (item is Favorite.Network) {
        val p = book.profile(item.target.id)?.takeIf(item::belongsTo) ?: return null
        return item.target.parents(profile = p).firstOrNull()
    }
    val file = entry.file ?: return null
    return parentsOf(Place.Device(file)).firstOrNull()
}

/** Resolve the current length on demand. A bookmark is not a cached file handle. */
internal fun MainActivity.favoriteFile(ref: Favorite.Network, profile: Profile): ViewerFile {
    require(!ref.folder && ref.belongsTo(profile))
    val target = ref.target
    val remote = Remote(profile.server, target.share, target.path)
    val stamp = book.login(profile.id).use { login ->
        if (login.server != profile.server || book.profile(profile.id) != profile) {
            throw RemoteProblem(msg(R.string.connection_reopen))
        }
        Network.open(login, remote).use { it.stamp() }
    }
    return ViewerFile(Item(remote.name, false, stamp.size, 0), remote = remote, profile = profile.id)
}

internal fun MainActivity.openShortcut(tab: Tab, item: Favorite, new: Boolean = false, choose: Boolean = false, asText: Boolean = false) {
    if (tab.loading || tab.at != Place.Favorites) return
    tab.cancelShortcut()
    if (item !in favorites.snapshot()) { refresh(tab); return }
    when (item) {
        is Favorite.Local -> {
            if (!canManage()) requestStorage(Place.Favorites)
            else if (volumes().any { it.root == item.file }) go(if (new) workspace.newTab() else tab, Place.Device(item.file))
            else { toast(msg(R.string.local_unavailable)); refresh(tab) }
        }
        is Favorite.Network -> {
            val at = item.target
            val p = book.profile(at.id)?.takeIf(item::belongsTo)
            if (p == null) { toast(msg(R.string.original_connection_gone)); refresh(tab); return }
            if (!book.ready(p.id)) {
                connectionForm(tab, p) { openShortcut(tab, item, new, choose, asText) }
                return
            }
            if (item.folder) {
                go(if (new) workspace.newTab() else tab, at)
                return
            }
            val request = tab.beginShortcut()
            async({ favoriteFile(item, p) }) { result ->
                if (!tab.finishShortcut(request) || !active || tab !== workspace.current ||
                    book.profile(at.id) != p || !book.ready(at.id) || item !in favorites.snapshot()) return@async
                result.onFailure { toast(it.explain()) }.onSuccess { file ->
                    if (!choose && isPicture(file.item.name)) startActivity(PhotoActivity.intent(this, listOf(file), 0))
                    else if (!choose && (asText || canPreviewDocument(file.item.name)))
                        previewDocument(file, asText)
                    else if (!choose && ArchiveFormat.detect(file.item.name) != null) archiveFile(tab, file)
                    else openElsewhere(file, choose)
                }
            }
        }
    }
}

internal fun MainActivity.shortcutOptions(tab: Tab, entry: Entry, item: Favorite) = actions(entry.item.name) {
    option(if (entry.item.folder) Glyph.FOLDER else Glyph.OPEN,
        if (entry.item.folder) msg(R.string.open_folder) else msg(R.string.open_file), entry.origin) { openShortcut(tab, item) }
    if (!entry.item.folder && item is Favorite.Network) {
        if (CodeSyntax.ambiguous(entry.item.name) || TextPreview.hasLayout(entry.item.name))
            option(Glyph.FILE, msg(R.string.preview_code), CodeSyntax.language(entry.item.name).orEmpty()) { openShortcut(tab, item, asText = true) }
        option(Glyph.APPS, msg(R.string.open_with), msg(R.string.another_app)) { openShortcut(tab, item, choose = true) }
    }
    option(Glyph.STAR, msg(R.string.remove_favorite), msg(R.string.keep_originals), ui.orange) { changeFavorites(tab, listOf(item), false) }
    favoriteParent(entry)?.let { parent ->
        option(Glyph.UP, msg(R.string.open_containing)) { go(tab, parent) }
    }
    if (entry.item.folder) option(Glyph.TABS, msg(R.string.open_new_tab)) { openShortcut(tab, item, true) }
    option(Glyph.MULTI, msg(R.string.multi_select)) { tab.choosing = true; tab.selected.add(entry); render() }
}
