package cn.k90.smb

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
                            return@runCatching Entry(Item(volume.name, true, 0, 0), shortcut = item, origin = "本机存储")
                        }
                        val parent = checked.parentFile?.relativeToOrNull(volume.root)?.path.orEmpty()
                        val source = if (parent.isEmpty()) volume.name
                            else volume.name + "  /  " + parent.replace("/", " / ")
                        checked.directoryEntry().copy(origin = source)
                    }.getOrNull()
                }
                local ?: Entry(Item(file.name, false, 0, 0), shortcut = item,
                    origin = if (storage == null) "本机 · 需要文件访问权限" else "本机 · 文件不存在或存储未连接")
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
                val source = (if (!book.ready(at.id)) "待登录 · " else "") + profile.name + " · " +
                    protocol + if (path.isEmpty()) "" else " / " + path.replace("\\", " / ")
                Entry(Item(name, item.folder, 0, 0), shortcut = item, origin = source)
            }
        }
    }
}

internal fun MainActivity.changeFavorites(tab: Tab, items: List<Favorite>, add: Boolean) {
    if (items.isEmpty()) { toast("请先选择项目"); return }
    if (add && items.filterIsInstance<Favorite.Network>().any { ref ->
            book.profile(ref.target.id)?.let(ref::belongsTo) != true
        }) { toast("连接已更改，请刷新后重试"); return }
    favorites.set(items, add)
    val multi = tab.choosing
    if (multi) {
        tab.selected.clear()
        tab.choosing = false
    }
    toast(if (add) "已加入收藏" else "已取消收藏")
    syncFavorites(multi)
}

internal fun MainActivity.favoriteAction(tab: Tab, items: List<Favorite>, current: Boolean = false,
                                         offer: (String, () -> Unit) -> Unit) {
    if (items.isEmpty()) return
    val saved = favorites.snapshot()
    val add = items.any { it !in saved }
    val label = when {
        !add -> "取消收藏"
        current -> "收藏此目录"
        else -> "添加收藏"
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
            throw RemoteProblem("连接已更改，请重新打开")
        }
        Network.open(login, remote).use { it.stamp() }
    }
    return ViewerFile(Item(remote.name, false, stamp.size, 0), remote = remote, profile = profile.id)
}

internal fun MainActivity.openShortcut(tab: Tab, item: Favorite, new: Boolean = false, choose: Boolean = false) {
    if (tab.loading || tab.at != Place.Favorites) return
    if (item !in favorites.snapshot()) { refresh(tab); return }
    when (item) {
        is Favorite.Local -> {
            if (!canManage()) requestStorage(Place.Favorites)
            else if (volumes().any { it.root == item.file }) go(if (new) workspace.newTab() else tab, Place.Device(item.file))
            else { toast("本机位置不可用，请检查原文件或存储设备"); refresh(tab) }
        }
        is Favorite.Network -> {
            val at = item.target
            val p = book.profile(at.id)?.takeIf(item::belongsTo)
            if (p == null) { toast("原连接已更改或移除"); refresh(tab); return }
            if (!book.ready(p.id)) {
                connectionForm(tab, p) { openShortcut(tab, item, new, choose) }
                return
            }
            if (item.folder) {
                go(if (new) workspace.newTab() else tab, at)
                return
            }
            val version = ++tab.generation
            async({ favoriteFile(item, p) }) { result ->
                if (!active || tab !== workspace.current || tab.generation != version ||
                    book.profile(at.id) != p || item !in favorites.snapshot()) return@async
                result.onFailure { toast(it.explain()) }.onSuccess { file ->
                    if (!choose && isPicture(file.item.name)) startActivity(PhotoActivity.intent(this, listOf(file), 0))
                    else if (!choose && (TextPreview.supports(file.item.name) || OfficePreview.supports(file.item.name)))
                        startActivity(DocumentActivity.intent(this, file))
                    else if (!choose && ArchiveFormat.detect(file.item.name) != null) archiveFile(tab, file)
                    else openElsewhere(file, choose)
                }
            }
        }
    }
}

internal fun MainActivity.shortcutOptions(tab: Tab, entry: Entry, item: Favorite) = actions(entry.item.name) {
    option(if (entry.item.folder) Glyph.FOLDER else Glyph.OPEN,
        if (entry.item.folder) "打开文件夹" else "打开文件", entry.origin) { openShortcut(tab, item) }
    if (!entry.item.folder && item is Favorite.Network) {
        option(Glyph.APPS, "打开方式", "选择其他应用") { openShortcut(tab, item, choose = true) }
    }
    option(Glyph.STAR, "取消收藏", "保留原文件和目录", ui.orange) { changeFavorites(tab, listOf(item), false) }
    favoriteParent(entry)?.let { parent ->
        option(Glyph.UP, "打开所在目录") { go(tab, parent) }
    }
    if (entry.item.folder) option(Glyph.TABS, "在新标签中打开") { openShortcut(tab, item, true) }
    option(Glyph.MULTI, "多选") { tab.choosing = true; tab.selected.add(entry); render() }
}
