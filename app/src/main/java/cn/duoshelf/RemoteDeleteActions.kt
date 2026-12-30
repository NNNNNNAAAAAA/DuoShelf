package cn.duoshelf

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
    if (entries.isEmpty()) return toast(msg(R.string.select_to_delete))
    val profile = book.profile(at.id) ?: return toast(msg(R.string.connection_removed))
    if (!canDeleteRemote(at, entries)) {
        return toast(if (profile.protocol in listOf(Protocol.DAV, Protocol.DAVS))
            msg(R.string.dav_delete_folder) else msg(R.string.cannot_delete))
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
            if (targets.inUse(job.request)) throw RemoteProblem(msg(R.string.delete_busy))
            lastChecked = job
        }
    }

    fun start(plan: RemoteDelete? = null): Unit = with(screen) {
        if (!current()) return@with toast(msg(R.string.selection_changed))
        if (state.localProgress != null) return@with toast(msg(R.string.wait_for_task))
        if (state.pending?.let { targets.contains(it.remote) } == true)
            return@with toast(msg(R.string.delete_pending))
        state.stopped = false
        state.localProgress = if (plan == null) msg(R.string.counting_remote) else msg(R.string.rechecking_remote)
        render()
        Screen.background.execute {
            val result = runCatching {
                check()
                requireNotNull(storage.login(book)).use { login ->
                    remoteTree(login, at.share).use { tree ->
                        if (plan == null) RemoteDelete.inspect(tree, directoryPath, entries.map { it.item }, ::check)
                        else {
                            plan.execute(tree, ::check, deleting = {
                                state.localProgress = msg(R.string.delete_progress, removed.size + 1, plan.total) +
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
                if (current()) ask(result.getOrThrow()) else toast(msg(R.string.selection_changed))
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
        if (failure == null) return@with toast(msg(R.string.remote_deleted, removed.size))
        val title = if (failure is Stopped) msg(R.string.delete_stopped) else if (removed.isEmpty()) msg(R.string.delete_failed) else msg(R.string.delete_partial)
        val detail = buildString {
            if (plan != null) append(msg(R.string.delete_confirmed, removed.size, plan.total) + "\n")
            if (failure !is Stopped) append(failure.explain()).append('\n')
            if (plan != null) append(msg(R.string.delete_check_server))
        }.trim()
        if (visible) AlertDialog.Builder(screen).setTitle(title).setMessage(detail).setPositiveButton(msg(R.string.got_it), null).show()
        else toast(title + " · " + msg(R.string.delete_confirmed_count, removed.size))
    }

    private fun ask(plan: RemoteDelete) = with(screen) {
        val message = buildString {
            append(msg(R.string.delete_server_warning) + "\n\n")
            append(profile.name).append(" · ").append(profile.protocol.title).append('\n')
            append(profile.server).append('/')
            if (profile.isSmb) append(at.share).append('/')
            if (directoryPath.isNotEmpty()) append(directoryPath.drop(1)).append('/')
            append("\n\n")
            for (root in plan.roots.take(5)) append(root.name).append(if (root.folder) "  " + msg(R.string.folder) + "\n" else "\n")
            if (plan.roots.size > 5) append(msg(R.string.more_selected, plan.roots.size - 5) + "\n")
            append("\n").append(msg(R.string.file_count, plan.total - plan.folders))
            if (plan.folders > 0) append(" · ").append(msg(R.string.folder_count_recursive, plan.folders))
            append(" · ").append(formatSize(plan.bytes))
            if (plan.hidden > 0) append("\n").append(msg(R.string.hidden_count, plan.hidden))
        }
        val dialog = AlertDialog.Builder(screen).setTitle(msg(R.string.remote_delete_question)).setMessage(message)
            .setNegativeButton(msg(R.string.cancel), null)
            .setPositiveButton(msg(R.string.confirm_delete)) { _, _ -> start(plan) }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.error)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }
}
