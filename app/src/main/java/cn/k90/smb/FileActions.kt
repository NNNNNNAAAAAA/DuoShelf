package cn.k90.smb

import android.app.AlertDialog
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import java.io.File

internal fun MainActivity.prompt(title: String, current: String, hint: String, accept: (String) -> Unit) {
    val dialog = Actions(this, title)
    val input = ui.input(title, current, hint)
    input.imeOptions = EditorInfo.IME_ACTION_DONE
    fun finishInput() {
        val content = input.text.toString().trim()
        if (content.isEmpty()) { input.error = "请填写名称"; return }
        dialog.done()
        accept(content)
    }
    input.setOnEditorActionListener { _, action, _ ->
        if (action == EditorInfo.IME_ACTION_DONE) { finishInput(); true } else false
    }
    dialog.root.put(input, top = 7)
    dialog.root.put(ui.button("确定") { finishInput() }, top = 12)
    dialog.show()
    input.requestFocus()
}

internal fun MainActivity.openFolder(tab: Tab, entry: Entry, new: Boolean = false) {
    val place = tab.at
    val target = when {
        entry.file != null -> Place.Device(entry.file)
        place is Place.Share && place.share.isEmpty() -> Place.Share(place.id, entry.item.name, "")
        place is Place.Share -> place.copy(path = child(place.path, entry.item.name))
        else -> return
    }
    go(if (new) workspace.newTab() else tab, target)
}

internal fun MainActivity.transferOptions(p: Profile, remote: Remote, size: Long, folder: String = "") {
    if (TransferService.current?.running == true) {
        toast("当前有一个任务正在运行")
        TransferActivity.launch(this)
        return
    }
    val prev = workspace.pending
    if (workspace.broken || prev != null && prev.remote != remote) {
        toast("请先处理已有断点")
        go(workspace.current, Place.Transfers)
        return
    }
    if (prev != null) { resume(prev, workspace.current); return }
    TransferActivity.launch(this, Selection(p.id, remote, size, History(this).plan(p), folder = folder))
}

internal fun MainActivity.folderOptions(tab: Tab) = actions(title(tab.at)) {
    val at = tab.at
    val here = (at as? Place.Device)?.folder
    val remote = at as? Place.Share
    val p = remote?.let { book.profile(it.id) }
    if (at.canPaste()) workspace.clip?.let { clip ->
        if (!clip.from(at) || !clip.move) {
            val label = if (clip.from(at)) "在这里创建副本" else "粘贴 " + clip.items.size + " 项"
            option(Glyph.PASTE, label, clip.verb + " · " + clip.source.label) { paste(tab) }
        }
        option(Glyph.TABS, "选择目标位置") { chooseDestination(tab) }
    }
    at.favorite()?.let { target ->
        favoriteAction(tab, listOf(target), current = true) { label, action ->
            option(Glyph.STAR, label, color = ui.orange, action = action)
        }
    }
    if (here != null) {
        option(Glyph.PLUS, "新建文件夹") {
            prompt("新建文件夹", "", "名称") { input ->
                localWork("新建文件夹") { files.mkdir(here, input) }
            }
        }
    }
    if (remote != null && remote.share.isNotEmpty() && p != null) {
        option(Glyph.PLUS, "新建文件夹", p.name) {
            prompt("在「" + p.name + "」新建文件夹", "", "名称") { input -> remoteMkdir(remote, input) }
        }
    }
    if (p?.isSmb == true) {
        if (remote.share.isEmpty()) option(Glyph.FOLDER, "按名称打开共享") { manualShare(tab, p) }
        else {
            val mounted = book.mounts().any { it.profile == p.id && it.share == remote.share && it.path == remote.path }
            option(if (mounted) Glyph.EJECT else Glyph.MOUNT, if (mounted) "卸载当前位置" else "挂载到系统文件", "只读 SMB", ui.violet) {
                mountFolder(tab, remote)
            }
        }
    }
    if (remote != null && p != null) {
        option(Glyph.SERVER, "切换连接", p.name) { go(tab, Place.NetworkHome) }
    }
    if (at.canSelect()) {
        option(Glyph.MULTI, "选择多个项目") { tab.choosing = true; render() }
    }
    option(Glyph.SORT, "排序方式", tab.order.title + if (tab.reverse) " · 反向" else "") {
        actions("排序方式") {
            Order.entries.forEach { order ->
                option(if (order == tab.order) Glyph.CHECK else Glyph.SORT, order.title,
                    if (order == tab.order) "再点一次切换升降序" else "") {
                    tab.reverse = order == tab.order && !tab.reverse
                    tab.order = order
                    tab.index = 0
                    tab.focusIndex = 0
                    tab.position = null
                    render()
                }
            }
        }
    }
    option(Glyph.REFRESH, "刷新目录") { refresh(tab) }
    option(Glyph.TABS, "在新标签打开当前位置") { go(workspace.newTab(), at) }
    option(Glyph.SPLIT, if (workspace.pair == null) "开启双栏" else "收起双栏") { workspace.dual(); refreshAll() }
    option(Glyph.HOME, "返回首页") { go(tab, Place.Home) }
}

internal fun MainActivity.renameEntry(at: Place, entry: Entry) {
    val file = entry.file
    if (file != null) {
        prompt("重命名", file.name, "文件名") { name ->
            localWork("重命名") {
                val result = files.rename(entry.item.checkLocal(file), name)
                favorites.rename(Favorite.Local(file), result.name)
            }
        }
    } else if (at is Place.Share && at.share.isNotEmpty()) {
        prompt("重命名远端项目", entry.item.name, "名称") { input -> remoteRename(at, entry.item, input) }
    }
}

internal fun MainActivity.restoreTrashed(trashed: Trashed) {
    localWork("恢复") { files.restore(trashed) }
}

internal fun MainActivity.eraseTrashed(trashed: Trashed) {
    confirm("永久删除？", "将从本机移除「" + trashed.original.name + "」及其中内容。此操作无法撤销。", "永久删除") {
        localWork("永久删除") { files.erase(trashed) }
    }
}

internal fun MainActivity.entryOptions(tab: Tab, entry: Entry) {
    val shortcut = entry.shortcut
    if (shortcut != null) shortcutOptions(tab, entry, shortcut)
    else fileOptions(tab, entry)
}

private fun MainActivity.fileOptions(tab: Tab, entry: Entry) = actions(entry.item.name) {
    val file = entry.file
    val at = tab.at
    val folder = entry.item.folder
    val trashed = entry.trash
    if (trashed != null) {
        option(Glyph.REFRESH, "恢复到原目录", trashed.original.path) { restoreTrashed(trashed) }
        option(Glyph.TRASH, "永久删除", "无法撤销", ui.error) { eraseTrashed(trashed) }
        return@actions
    }
    if (folder) {
        option(Glyph.FOLDER, "打开文件夹") { openFolder(tab, entry) }
        option(Glyph.TABS, "在新标签中打开") { openFolder(tab, entry, true) }
    } else {
        option(Glyph.OPEN, openLabel(entry.item.name),
            when {
                file != null -> ""
                isPdf(entry.item.name) || isEpub(entry.item.name) || OfficePreview.supports(entry.item.name) ||
                    ArchiveFormat.detect(entry.item.name) != null -> "临时读取完整文件 · " + formatSize(entry.item.size)
                else -> "按需读取远程文件"
            }) { launchFile(tab, entry) }
        if (!canPreviewDocument(entry.item.name) && !isPicture(entry.item.name) &&
            ArchiveFormat.detect(entry.item.name) == null && mediaType(entry.item.name).substringBefore('/') !in setOf("video", "audio")) {
            option(Glyph.FILE, "按文本预览", "只读前 256 KiB") { launchFile(tab, entry, asText = true) }
        }
        option(Glyph.APPS, "打开方式", "选择其他应用") { launchFile(tab, entry, choose = true) }
        if (file != null) option(Glyph.SHARE, "分享…") { launchFile(tab, entry, true) }
    }
    at.favorite(entry)?.let { target ->
        favoriteAction(tab, listOf(target)) { label, action ->
            option(Glyph.STAR, label, color = ui.orange, action = action)
        }
    }
    if (at == Place.Favorites) favoriteParent(entry)?.let { parent ->
        option(Glyph.UP, "打开所在目录") { go(tab, parent) }
    }
    if (at.canSelect()) {
        option(Glyph.COPY, "复制") { copySelection(tab, false, listOf(entry)) }
        option(Glyph.MOVE, "剪切") { copySelection(tab, true, listOf(entry)) }
        option(Glyph.MULTI, "多选") { tab.choosing = true; tab.selected.add(entry); render() }
        option(Glyph.ARCHIVE, "压缩", "ZIP、7z 或 TAR") { pack(tab, listOf(entry)) }
    }
    if (file != null) {
        option(Glyph.EDIT, "重命名") { renameEntry(at, entry) }
        option(Glyph.TRASH, "移入回收站", "", ui.error) { confirmTrash(listOf(entry)) }
    } else if (at is Place.Share) {
        val profile = book.profile(at.id) ?: return@actions
        if (at.share.isNotEmpty()) {
            option(Glyph.EDIT, "重命名", profile.name) { renameEntry(at, entry) }
            if (canDeleteRemote(at, listOf(entry))) {
                option(Glyph.TRASH, "删除", "从服务器删除，无法从本机回收站恢复", ui.error) {
                    confirmRemoteDelete(tab, at, listOf(entry))
                }
            }
        }
        if (!folder) {
            val remote = Remote(profile.server, at.share, child(at.path, entry.item.name))
            option(Glyph.DRIVE, "复制到本机下载目录", "直接保存到 Download") {
                copyToDownloads(profile, at, entry.item)
            }
            option(Glyph.TUNE, "高级传输选项", if (profile.isSmb) "测速、并发与校验" else "指定 SHA-256 校验值") {
                transferOptions(profile, remote, entry.item.size)
            }
        } else if (profile.isSmb) {
            val target = if (at.share.isEmpty()) Place.Share(at.id, entry.item.name, "")
                else at.copy(path = child(at.path, entry.item.name))
            option(Glyph.MOUNT, "挂载此文件夹", "在系统文件选择器中提供只读访问", ui.violet) { mountFolder(tab, target) }
        }
    }
    option(Glyph.INFO, "属性") {
        val path = file?.path ?: (at as? Place.Share)?.let { it.share + " / " + child(it.path, entry.item.name).replace("\\"," / ") }.orEmpty()
        val detail = listOf(path, if (folder) "文件夹" else formatSize(entry.item.size),
            if (entry.item.modified > 0) java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.item.modified)) else "",
            if (at is Place.Share) book.profile(at.id)?.protocol?.title.orEmpty() else "").filter { it.isNotBlank() }.joinToString("\n\n")
        AlertDialog.Builder(this@fileOptions).setTitle(entry.item.name).setMessage(detail).setPositiveButton("关闭", null).show()
    }
}

internal fun MainActivity.trashSelected(tab: Tab) = confirmTrash(tab.selected.filter { it.file != null })

internal fun MainActivity.confirmTrash(targets: List<Entry>) {
    if (targets.isEmpty()) { toast("请先选择文件"); return }
    val message = if (targets.size == 1) "可从本机回收站恢复「" + targets.first().item.name + "」。"
        else "将移动 " + targets.size + " 个项目及其内容，稍后可恢复。"
    confirm("移入回收站？", message, "移入") {
        localWork("移入回收站") { progress ->
            for (entry in targets) {
                val file = entry.item.checkLocal(requireNotNull(entry.file))
                progress(file.name, 0)
                files.trash(file)
            }
        }
    }
}

internal fun MainActivity.chooseDestination(tab: Tab) = actions("选择目标位置") {
    val clip = workspace.clip ?: return@actions
    fun open(at: Place) {
        val existing = workspace.tabs.firstOrNull { it.at == at }
        if (existing != null) {
            workspace.select(existing)
            refresh(existing)
        } else {
            val pane = workspace.visible().firstOrNull { it != tab }
            go(pane ?: workspace.newTab(), at)
        }
    }
    for (other in workspace.tabs.filter { it != tab && it.at.canPaste() && !clip.from(it.at) }) {
        option(Glyph.TABS, title(other.at), "已打开的标签") { workspace.select(other); refresh(other) }
    }
    option(Glyph.DRIVE, "本机文件") { open(Place.Device(primaryRoot)) }
    option(Glyph.DOWNLOAD, "下载目录") { open(Place.Device(File(primaryRoot, android.os.Environment.DIRECTORY_DOWNLOADS))) }
    for (profile in book.profiles()) {
        option(Glyph.SERVER, profile.name, profile.protocol.title + " · " + profile.server) {
            open(Place.Share(profile.id, profile.firstShare, profile.firstFolder))
        }
    }
    option(Glyph.PLUS, "其他连接") { open(Place.NetworkHome) }
}
