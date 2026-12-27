package cn.k90.smb

import android.app.AlertDialog

internal fun MainActivity.canDeleteRemote(at: Place.Share, entries: List<Entry>): Boolean {
    if (!validName(at.share) || entries.isEmpty() || entries.any {
            it.file != null || it.shortcut != null || it.trash != null
        }) return false
    val profile = book.profile(at.id) ?: return false
    return (profile.protocol !in listOf(Protocol.DAV, Protocol.DAVS) || entries.none { it.item.folder }) &&
        Favorite.Network(at, true).belongsTo(profile)
}

internal fun MainActivity.confirmRemoteDelete(tab: Tab, at: Place.Share, entries: List<Entry>) {
    if (entries.isEmpty()) return toast("请先选择要删除的项目")
    val profile = book.profile(at.id) ?: return toast("连接已移除")
    if (!canDeleteRemote(at, entries)) {
        return toast(if (profile.protocol in listOf(Protocol.DAV, Protocol.DAVS))
            "请进入 WebDAV 文件夹，选择文件删除" else "不能删除此项目")
    }
    DeleteAction(this, tab, at, profile, entries.toList()).start()
}

/** Scan without writing, release the connection while the dialog is open, then revalidate. */
private class DeleteAction(
    val screen: MainActivity, val tab: Tab, val at: Place.Share,
    val profile: Profile, val entries: List<Entry>
) {
    private val storage = Storage(profile, at.share)
    private val state = screen.workspace
    private val generation = tab.generation
    private val connections = Connections.revision
    private val multi = tab.choosing
    private val directoryPath = at.folderPath()
    private val removed = hashSetOf<String>()
    private val targets = DeleteTargets(storage, directoryPath, entries.map { it.item })
    private var lastChecked: TransferJob? = null

    private fun current(): Boolean {
        if (state.current !== tab || tab.at != at || tab.generation != generation || tab.loading ||
            connections != Connections.revision || tab.choosing != multi) return false
        val rows = tab.rows.toHashSet()
        return entries.all { it in rows } && (!multi || tab.selected == entries.toSet())
    }

    private fun check() {
        if (state.stopped) throw Stopped()
        if (connections != Connections.revision) changedSelection()
        val job = TransferService.current ?: return
        if (job !== lastChecked && job.running) {
            if (targets.inUse(job.request)) throw RemoteProblem("所选项目正在传输，请稍后再删除")
            lastChecked = job
        }
    }

    fun start(plan: RemoteDelete? = null): Unit = with(screen) {
        if (!current()) return@with toast("目录或选择已变化，请重新选择")
        if (state.localProgress != null) return@with toast("请先等待当前操作完成")
        if (state.pending?.let { targets.contains(it.remote) } == true)
            return@with toast("所选项目还有传输断点，请先完成或取消传输")
        state.stopped = false
        state.localProgress = if (plan == null) "正在统计远程项目…" else "正在复核远程项目…"
        render()
        Screen.background.execute {
            val result = runCatching {
                check()
                requireNotNull(storage.login(book)).use { login ->
                    remoteTree(login, at.share).use { tree ->
                        if (plan == null) RemoteDelete.inspect(tree, directoryPath, entries.map { it.item }, ::check)
                        else {
                            plan.execute(tree, ::check, deleting = {
                                state.localProgress = "正在删除 " + (removed.size + 1) + " / " + plan.total +
                                    "  ·  " + it.item.name
                            }, removed = { removed.add(it.path) })
                            plan
                        }
                    }
                }
            }
            handler.post { finish(plan, result) }
        }
    }

    private fun finish(plan: RemoteDelete?, result: Result<RemoteDelete>): Unit = with(screen) {
        state.localProgress = null
        val visible = active && !isDestroyed && !isFinishing
        if (plan == null && (result.isSuccess || state.stopped)) {
            render()
            if (visible && !state.stopped) {
                if (current()) ask(result.getOrThrow()) else toast("目录或选择已变化，请重新选择")
            }
            return@with
        }

        if (removed.isNotEmpty()) {
            val saved = favorites.snapshot().filterIsInstance<Favorite.Network>().filter {
                it.target.id == at.id && it.target.share == at.share && it.target.folderPath() in removed
            }
            if (saved.isNotEmpty()) favorites.set(saved, false)
            state.clip?.takeIf { it.source == storage }?.let { clip ->
                val keep = clip.items.filterNot { it.path in removed }
                if (keep.size != clip.items.size) state.clip = if (keep.isEmpty()) null else clip.copy(items = keep)
            }
        }
        if (current() && multi) {
            tab.choosing = false
            tab.selected.clear()
        }
        FileClipboard.filesChanged()
        state.redraw?.invoke()
        val failure = result.exceptionOrNull()
        if (failure == null) return@with toast("已从服务器删除 " + removed.size + " 项")
        val title = if (failure is Stopped) "删除已停止" else if (removed.isEmpty()) "未能完成删除" else "部分项目已删除"
        val detail = buildString {
            if (plan != null) append("已确认删除 ").append(removed.size).append(" / ").append(plan.total).append(" 项。\n")
            if (failure !is Stopped) append(failure.explain()).append('\n')
            if (plan != null) append("已删除的内容无法撤销，请刷新核对服务器上的剩余项目。")
        }.trim()
        if (visible) AlertDialog.Builder(screen).setTitle(title).setMessage(detail).setPositiveButton("知道了", null).show()
        else toast(title + "，已确认删除 " + removed.size + " 项")
    }

    private fun ask(plan: RemoteDelete) = with(screen) {
        val message = buildString {
            append("将从服务器删除，无法从本机回收站恢复。\n\n")
            append(profile.name).append(" · ").append(profile.protocol.title).append('\n')
            append(profile.server).append('/')
            if (profile.isSmb) append(at.share).append('/')
            if (directoryPath.isNotEmpty()) append(directoryPath.drop(1)).append('/')
            append("\n\n")
            for (root in plan.roots.take(5)) append("「").append(root.name).append("」").append(if (root.folder) "  文件夹\n" else "\n")
            if (plan.roots.size > 5) append("另有 ").append(plan.roots.size - 5).append(" 个所选项目\n")
            append("\n共 ").append(plan.total - plan.folders).append(" 个文件")
            if (plan.folders > 0) append("、").append(plan.folders).append(" 个文件夹（含子目录）")
            append(" · ").append(formatSize(plan.bytes))
            if (plan.hidden > 0) append("\n其中包含 ").append(plan.hidden).append(" 个隐藏项目")
        }
        val dialog = AlertDialog.Builder(screen).setTitle("删除远程项目？").setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认删除") { _, _ -> start(plan) }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.error)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }
}
