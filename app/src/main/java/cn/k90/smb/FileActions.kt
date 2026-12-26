package cn.k90.smb

import android.app.AlertDialog
import android.content.Intent
import android.os.Environment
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

internal fun MainActivity.launchFile(tab: Tab, entry: Entry, share: Boolean = false) {
    val local = entry.file
    val location = tab.at as? Place.Share
    val request = if (local != null) {
        OpenFiles.intent(this, entry.item, file = local, share = share)
    } else {
        val at = location ?: return
        val profile = book.profile(at.id) ?: return
        OpenFiles.intent(this, entry.item, remote = Remote(profile.server, at.share, child(at.path, entry.item.name)),
            profile = profile.id, share = share)
    }
    try { startActivity(if (share) Intent.createChooser(request, "分享文件") else request) }
    catch (_: Exception) { toast("没有可打开此类型文件的应用") }
}

internal fun MainActivity.download(p: Profile, remote: Remote, size: Long, folder: String = "") {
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
    if (here != null) {
        option(Glyph.PLUS, "新建文件夹") {
            prompt("新建文件夹", "", "名称") { input ->
                localWork("新建文件夹") { files.mkdir(here, input) }
            }
        }
        option(Glyph.STAR, if (here in favorites()) "取消收藏" else "收藏此目录", "", ui.orange) { toggleFavorite(here) }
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
    if (at is Place.Kind || at == Place.Favorites || here != null) {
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

internal fun MainActivity.entryOptions(tab: Tab, entry: Entry) = actions(entry.item.name) {
    val file = entry.file
    val at = tab.at
    val folder = entry.item.folder
    val trashed = entry.trash
    if (trashed != null) {
        option(Glyph.REFRESH, "恢复到原目录", trashed.original.path) { localWork("恢复") { files.restore(trashed) } }
        option(Glyph.TRASH, "永久删除", "无法撤销", ui.error) {
            confirm("永久删除？", "将从本机移除「" + trashed.original.name + "」及其中内容。此操作无法撤销。", "永久删除") {
                localWork("永久删除") { files.erase(trashed) }
            }
        }
        return@actions
    }
    if (folder) {
        option(Glyph.FOLDER, "打开文件夹") { openFolder(tab, entry) }
        option(Glyph.TABS, "在新标签中打开") { openFolder(tab, entry, true) }
    } else {
        option(Glyph.OPEN, "打开文件", if (file == null) "由其他应用按需读取" else "") { launchFile(tab, entry) }
        if (file != null) option(Glyph.SHARE, "分享…") { launchFile(tab, entry, true) }
    }
    if (file != null) {
        option(Glyph.MULTI, "多选") { tab.choosing = true; tab.selected.add(file); render() }
        option(Glyph.COPY, "复制") { tab.selected.add(file); localClipboard(tab, false) }
        option(Glyph.MOVE, "剪切") { tab.selected.add(file); localClipboard(tab, true) }
        option(Glyph.EDIT, "重命名") {
            prompt("重命名", file.name, "文件名") { name ->
                localWork("重命名") { files.rename(file, name) }
            }
        }
        option(Glyph.STAR, if (file in favorites()) "取消收藏" else "添加收藏", "", ui.orange) { toggleFavorite(file) }
        option(Glyph.TRASH, "移入回收站", "", ui.error) {
            confirm("移入回收站？", "可从本机回收站恢复「" + file.name + "」。", "移入") {
                localWork("移入回收站") { files.trash(file) }
            }
        }
    } else if (at is Place.Share) {
        val profile = book.profile(at.id) ?: return@actions
        if (!folder) {
            val remote = Remote(profile.server, at.share, child(at.path, entry.item.name))
            option(Glyph.DOWNLOAD, "下载到 Download") { download(profile, remote, entry.item.size) }
            option(Glyph.COPY, "选择本机目标文件夹", "可切换标签或粘贴到另一栏") {
                workspace.cut = null
                workspace.download = RemoteClip(profile.id, remote, entry.item.size)
                val target = workspace.visible().firstOrNull { it.at is Place.Device }
                    ?: workspace.tabs.firstOrNull { it.at is Place.Device }
                if (target != null) {
                    workspace.select(target)
                    refresh(target)
                } else {
                    val paired = workspace.visible().firstOrNull { it != tab }
                    go(paired ?: workspace.newTab(), Place.Device(primaryRoot))
                }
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
            if (file == null) "远端只读" else "").filter { it.isNotBlank() }.joinToString("\n\n")
        AlertDialog.Builder(this@entryOptions).setTitle(entry.item.name).setMessage(detail).setPositiveButton("关闭", null).show()
    }
}

internal fun MainActivity.localClipboard(tab: Tab, move: Boolean) {
    if (tab.selected.isEmpty()) { toast("请先选中项目"); return }
    workspace.download = null
    workspace.cut = LocalClip(tab.selected.toList(), move)
    tab.choosing = false
    tab.selected.clear()
    toast("进入目标目录后点粘贴")
    render()
}

internal fun MainActivity.trashSelected(tab: Tab) {
    val targets = tab.selected.toList()
    if (targets.isEmpty()) { toast("请先选择文件"); return }
    confirm("移入回收站？", "将移动 " + targets.size + " 个项目及其内容，稍后可恢复。", "移入") {
        localWork("移入回收站") { progress ->
            for (file in targets) { progress(file.name, 0); files.trash(file) }
        }
    }
}

internal fun MainActivity.paste(tab: Tab, folder: File) {
    val pick = workspace.download
    val filesToCopy = workspace.cut
    when {
        pick != null -> {
            val p = book.profile(pick.profileId) ?: return
            workspace.download = null
            val target = if (folder == File(primaryRoot, Environment.DIRECTORY_DOWNLOADS)) "" else folder.path
            download(p, pick.remote, pick.size, target)
        }
        filesToCopy != null -> localWork(if (filesToCopy.move) "移动" else "复制", filesToCopy) { progress ->
            files.paste(filesToCopy.files, folder, filesToCopy.move, progress)
        }
    }
}
