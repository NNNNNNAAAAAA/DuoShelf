package cn.duoshelf

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.view.KeyEvent
import android.widget.EditText
import android.widget.GridView
import java.io.File

internal fun Place.canSelect() = this is Place.Device || this is Place.Kind || this == Place.Favorites ||
    this is Place.Share && share.isNotEmpty()
internal fun Place.canPaste() = this is Place.Device || this is Place.Share && share.isNotEmpty()

internal fun MainActivity.storage(at: Place) = if (at is Place.Share)
    Storage(book.profile(at.id) ?: throw RemoteProblem(msg(R.string.connection_removed)), at.share) else Storage()
internal fun Place.folderPath(): String = when (this) {
    is Place.Device -> folder.portablePath
    is Place.Share -> if (path.isEmpty()) "" else "/" + path.replace('\\', '/')
    else -> ""
}

internal fun FileClip.from(at: Place): Boolean {
    val matches = when (at) {
        is Place.Device -> source.local
        is Place.Share -> source.profile?.id == at.id && source.share == at.share
        else -> false
    }
    return matches && items.all { it.path.parentPath() == at.folderPath() }
}

internal fun Workspace.pasteBar(tab: Tab): FileClip? {
    val selected = clip ?: return null
    if (!tab.at.canPaste() || tab.choosing) return null
    val candidates = visible().filter { it.at.canPaste() && !it.choosing && !selected.from(it.at) }
    // A clipboard is shared across windows. Give just the receiving pane the primary action.
    if (candidates.isEmpty()) return selected.takeIf { current == tab }
    if (candidates.size == 1) return selected.takeIf { candidates.single() == tab }
    return selected
}

internal fun MainActivity.selectAll(tab: Tab) {
    if (!tab.at.canSelect()) return
    tab.choosing = true
    val visible = tab.rows.filter { it.item.name.contains(tab.query.trim(), true) }
    if (visible.all { it in tab.selected }) tab.selected.removeAll(visible.toSet())
    else tab.selected.addAll(visible)
    render()
}

internal fun MainActivity.clipboardKey(event: KeyEvent): Boolean {
    if (!event.isCtrlPressed || frame.findFocus() is EditText) return false
    val tab = workspace.current
    if (!tab.at.canSelect() || tab.loading) return false
    when (event.keyCode) {
        KeyEvent.KEYCODE_A -> selectAll(tab)
        KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_X -> {
            val current = (frame.findFocus() as? GridView)?.selectedItem as? Entry
            val entries = if (tab.choosing) tab.selected.toList() else listOfNotNull(current)
            copySelection(tab, event.keyCode == KeyEvent.KEYCODE_X, entries)
        }
        KeyEvent.KEYCODE_V -> paste(tab)
        else -> return false
    }
    return true
}

internal fun MainActivity.selection(at: Place, entries: List<Entry>, move: Boolean = false): FileClip {
    val storage = storage(at)
    val parent = at.folderPath()
    val picked = entries.map {
        require(it.shortcut == null && it.trash == null && (it.file != null) == storage.local) { msg(R.string.refresh_select) }
        Picked(it.file?.portablePath ?: joinPath(parent, it.item.name), it.item)
    }
    return FileClip(storage, picked, move)
}

internal fun MainActivity.copySelection(tab: Tab, move: Boolean, entries: List<Entry> = tab.selected.toList()) {
    if (!tab.at.canSelect() || entries.isEmpty()) { toast(msg(R.string.select_first)); return }
    if (entries.any { it.shortcut != null }) { toast(msg(R.string.open_parent_first)); return }
    val clip = try {
        selection(tab.at, entries, move)
    } catch (e: Exception) { toast(e.explain()); return }
    workspace.clip = clip
    tab.choosing = false
    tab.selected.clear()
    toast(if (move) msg(R.string.cut_hint) else msg(R.string.copy_hint))
    render()
}

internal fun MainActivity.paste(tab: Tab) {
    val clip = workspace.clip ?: run { toast(msg(R.string.copy_first)); return }
    val at = tab.at
    if (!at.canPaste() || tab.loading || tab.error.isNotBlank()) { toast(msg(R.string.open_destination)); return }
    val dest = try { storage(at) } catch (e: Exception) { toast(e.explain()); return }
    val folder = at.folderPath()
    if (clip.move && clip.from(at)) { toast(msg(R.string.already_here)); return }
    if (clip.source.local && at is Place.Device) {
        val paths = clip.items.map { File(it.path) }
        val fs = files
        if (!clip.move || paths.all { fs.volume(it) == fs.volume(at.folder) }) {
            localWork(clip.verb, clip) { progress ->
                val start = System.nanoTime()
                var size = 0L
                clip.items.forEach { it.item.checkLocal(File(it.path)) }
                val saved = fs.paste(paths, at.folder, clip.move) { name, bytes ->
                    size += bytes
                    progress(name, bytes)
                }
                val duration = (System.nanoTime() - start).coerceAtLeast(1) / 1e9
                runCatching { History(applicationContext).addLocal(clip, saved, at.folder, size, duration) }
            }
            return
        }
    }
    fun begin() {
        if (workspace.clip !== clip || tab.at != at) { toast(msg(R.string.paste_again)); return }
        startPaste(clip, dest, folder)
    }
    if (clip.move || !dest.local) {
        val action = when {
            !clip.move -> msg(R.string.copy_details)
            clip.directMove(dest) -> msg(R.string.direct_move_details)
            clip.source.local -> msg(R.string.local_move_details)
            else -> msg(R.string.remote_move_details)
        }
        fun endpoint(storage: Storage, label: String) = storage.profile?.let {
            label + "\n" + it.protocol.title + " · " + it.server
        } ?: label
        val question = if (clip.items.size > 1) {
            msg(if (clip.move) R.string.move_many_question else R.string.copy_many_question, clip.items.size)
        } else msg(if (clip.move) R.string.move_question else R.string.copy_question, clip.name)
        val paths = msg(R.string.source_target, endpoint(clip.source, clip.origin), endpoint(dest, dest.display(folder)))
        confirm(question, paths + "\n\n" + action, msg(if (clip.move) R.string.confirm_move else R.string.confirm_copy)) {
            begin()
        }
    } else begin()
}

internal fun MainActivity.copyToDownloads(p: Profile, at: Place.Share, item: Item) {
    val clip = FileClip(Storage(p, at.share), listOf(Picked(joinPath(at.folderPath(), item.name), item)), false)
    startPaste(clip, Storage(), "")
}

private fun MainActivity.startPaste(clip: FileClip, dest: Storage, folder: String) {
    if (TransferService.current?.running == true) {
        toast(msg(R.string.clipboard_retained))
        TransferActivity.launch(this)
        return
    }
    val one = clip.items.singleOrNull()
    val fast = !clip.move && !clip.source.local && dest.local && one != null && !one.item.folder
    val downloads = File(primaryRoot, Environment.DIRECTORY_DOWNLOADS)
    val storage = files
    val localFolder = if (dest.local && fast && (folder.isEmpty() || folder == downloads.path)) {
        if (Build.VERSION.SDK_INT < 29) downloads.path else ""
    } else folder
    if (fast && Build.VERSION.SDK_INT < 29 && !canManage()) {
        workspace.clip = clip
        requestStorage(Place.Device(downloads))
        return
    }
    if (fast && (workspace.broken || workspace.pending != null)) {
        toast(msg(R.string.resolve_resume))
        go(workspace.current, Place.Transfers)
        return
    }
    if (fast && one!!.item.size < 0) { toast(msg(R.string.no_remote_size)); return }
    val plan = clip.source.profile?.let { History(this).plan(it) }
    Screen.background.execute {
        val job = runCatching {
            val input = clip.source.login(book)
            try {
                if (fast) {
                    val p = requireNotNull(clip.source.profile)
                    val selected = requireNotNull(one)
                    val remote = Remote(p.server, clip.source.share, selected.path.removePrefix("/").replace('/', '\\'))
                    Request(requireNotNull(input), remote, selected.item.size, requireNotNull(plan),
                        profileId = p.id, folder = localFolder)
                } else {
                    PasteRequest(clip, dest, folder, storage, input, if (clip.directMove(dest)) null else dest.login(book))
                }
            } catch (e: Throwable) {
                input?.close()
                throw e
            }
        }
        handler.post {
            val request = job.getOrElse { toast(it.explain()); return@post }
            if (!active || isDestroyed || isFinishing) { request.close(); return@post }
            try {
                TransferService.start(this, request)
            } catch (_: Exception) {
                request.close()
                toast(msg(R.string.transfer_start_failed))
                return@post
            }
            if (workspace.clip === clip) workspace.clip = null
            render()
            askForNotices()
        }
    }
}

internal fun Screen.askForNotices() {
    val prefs = getSharedPreferences("manager", android.content.Context.MODE_PRIVATE)
    if (Build.VERSION.SDK_INT >= 33 && !tv &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
        !prefs.getBoolean("askedNotices", false)) {
        prefs.edit().putBoolean("askedNotices", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 90)
    }
}

internal fun MainActivity.remoteMkdir(at: Place.Share, name: String) {
    val dest = try { storage(at) } catch (e: Exception) { toast(e.explain()); return }
    async({
        val path = joinPath(at.folderPath(), LocalFiles.name(name))
        requireNotNull(dest.login(book)).use { login ->
            remoteTree(login, dest.share).use { it.mkdir(path) }
        }
    }) { result ->
        result.onFailure { toast(it.explain()) }.onSuccess {
            FileClipboard.filesChanged()
            refreshAll()
        }
    }
}

internal fun MainActivity.remoteRename(at: Place.Share, item: Item, name: String) {
    if (item.name == name) return
    val storage = try { storage(at) } catch (e: Exception) { toast(e.explain()); return }
    async({
        val parent = at.folderPath()
        val path = joinPath(parent, item.name)
        val target = joinPath(parent, LocalFiles.name(name))
        requireNotNull(storage.login(book)).use { login ->
            remoteTree(login, storage.share).use { tree ->
                val entries = tree.children(parent)
                val now = entries.singleOrNull { it.name == item.name }
                if (now == null || now.unsafe || item.replacedBy(now) || now.folder != item.folder || !item.folder &&
                    (now.size != item.size || now.modified != item.modified)) throw RemoteProblem(msg(R.string.item_changed_retry))
                if (entries.any { it.name.equals(name, true) }) throw RemoteProblem(msg(R.string.destination_taken))
                tree.rename(path,target,item.folder)
                favorites.rename(Favorite.Network(at.copy(path = child(at.path, item.name)), item.folder), name)
            }
        }
    }) { result ->
        result.onFailure { toast(it.explain()) }.onSuccess {
            FileClipboard.filesChanged()
            refreshAll()
        }
    }
}
