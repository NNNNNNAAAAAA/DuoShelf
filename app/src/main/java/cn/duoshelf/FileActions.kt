package cn.duoshelf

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
        if (content.isEmpty()) { input.error = msg(R.string.name_required); return }
        dialog.done()
        accept(content)
    }
    input.setOnEditorActionListener { _, action, _ ->
        if (action == EditorInfo.IME_ACTION_DONE) { finishInput(); true } else false
    }
    dialog.root.put(input, top = 7)
    dialog.root.put(ui.button(msg(R.string.ok)) { finishInput() }, top = 12)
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
        toast(msg(R.string.task_active))
        TransferActivity.launch(this)
        return
    }
    val prev = workspace.pending
    if (workspace.broken || prev != null && prev.remote != remote) {
        toast(msg(R.string.resolve_checkpoint))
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
            val label = if (clip.from(at)) msg(R.string.duplicate_here) else msg(R.string.paste_count, clip.items.size)
            option(Glyph.PASTE, label, clip.verb + " · " + clip.source.label) { paste(tab) }
        }
        option(Glyph.TABS, msg(R.string.choose_target)) { chooseDestination(tab) }
    }
    at.favorite()?.let { target ->
        favoriteAction(tab, listOf(target), current = true) { label, action ->
            option(Glyph.STAR, label, color = ui.orange, action = action)
        }
    }
    if (here != null) {
        option(Glyph.PLUS, msg(R.string.new_folder)) {
            prompt(msg(R.string.new_folder), "", msg(R.string.name)) { input ->
                localWork(msg(R.string.new_folder)) { files.mkdir(here, input) }
            }
        }
    }
    if (remote != null && remote.share.isNotEmpty() && p != null) {
        option(Glyph.PLUS, msg(R.string.new_folder), p.name) {
            prompt(msg(R.string.new_folder_at, p.name), "", msg(R.string.name)) { input -> remoteMkdir(remote, input) }
        }
    }
    if (p?.isSmb == true) {
        if (remote.share.isEmpty()) option(Glyph.FOLDER, msg(R.string.share_by_name)) { manualShare(tab, p) }
        else {
            val mounted = book.mounts().any { it.profile == p.id && it.share == remote.share && it.path == remote.path }
            option(if (mounted) Glyph.EJECT else Glyph.MOUNT, if (mounted) msg(R.string.unmount_here) else msg(R.string.mount_documents), msg(R.string.smb_read_only), ui.violet) {
                mountFolder(tab, remote)
            }
        }
    }
    if (remote != null && p != null) {
        option(Glyph.SERVER, msg(R.string.switch_connection), p.name) { go(tab, Place.NetworkHome) }
    }
    if (at.canSelect()) {
        option(Glyph.MULTI, msg(R.string.select_multiple)) { tab.choosing = true; render() }
    }
    option(Glyph.SORT, msg(R.string.sort_by), tab.order.title + if (tab.reverse) " · " + msg(R.string.reverse_sort) else "") {
        actions(msg(R.string.sort_by)) {
            Order.entries.forEach { order ->
                option(if (order == tab.order) Glyph.CHECK else Glyph.SORT, order.title,
                    if (order == tab.order) msg(R.string.sort_hint) else "") {
                    tab.chooseSort(order)
                    render()
                }
            }
        }
    }
    option(Glyph.REFRESH, msg(R.string.refresh_folder)) { refresh(tab) }
    option(Glyph.TABS, msg(R.string.location_new_tab)) { go(workspace.newTab(), at) }
    option(Glyph.SPLIT, if (workspace.pair == null) msg(R.string.enable_dual) else msg(R.string.disable_dual)) { workspace.dual(); refreshAll() }
    option(Glyph.HOME, msg(R.string.go_home)) { go(tab, Place.Home) }
}

internal fun MainActivity.renameEntry(at: Place, entry: Entry) {
    val file = entry.file
    if (file != null) {
        prompt(msg(R.string.rename), file.name, msg(R.string.file_name)) { name ->
            localWork(msg(R.string.rename)) {
                val result = files.rename(entry.item.checkLocal(file), name)
                favorites.rename(Favorite.Local(file), result.name)
            }
        }
    } else if (at is Place.Share && at.share.isNotEmpty()) {
        prompt(msg(R.string.rename_remote), entry.item.name, msg(R.string.name)) { input -> remoteRename(at, entry.item, input) }
    }
}

internal fun MainActivity.restoreTrashed(trashed: Trashed) {
    localWork(msg(R.string.restore)) { files.restore(trashed) }
}

internal fun MainActivity.eraseTrashed(trashed: Trashed) {
    confirm(msg(R.string.delete_permanently_question), msg(R.string.delete_permanently_body, trashed.original.name), msg(R.string.delete_forever)) {
        localWork(msg(R.string.delete_forever)) { files.erase(trashed) }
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
        option(Glyph.REFRESH, msg(R.string.restore_original), trashed.original.path) { restoreTrashed(trashed) }
        option(Glyph.TRASH, msg(R.string.delete_forever), msg(R.string.irreversible), ui.error) { eraseTrashed(trashed) }
        return@actions
    }
    if (folder) {
        option(Glyph.FOLDER, msg(R.string.open_folder)) { openFolder(tab, entry) }
        option(Glyph.TABS, msg(R.string.open_new_tab)) { openFolder(tab, entry, true) }
    } else {
        option(Glyph.OPEN, openLabel(entry.item.name),
            when {
                file != null -> ""
                isPdf(entry.item.name) || ebookKind(entry.item.name) != null || OfficePreview.supports(entry.item.name) ||
                    ArchiveFormat.detect(entry.item.name) != null -> msg(R.string.temporary_full_file, formatSize(entry.item.size))
                else -> msg(R.string.read_on_demand)
            }) { launchFile(tab, entry) }
        if (CodeSyntax.ambiguous(entry.item.name) || TextPreview.hasLayout(entry.item.name)) {
            option(Glyph.FILE, msg(R.string.preview_code), CodeSyntax.language(entry.item.name).orEmpty()) { launchFile(tab, entry, asText = true) }
        } else if (!canPreviewDocument(entry.item.name) && !isPicture(entry.item.name) &&
            ArchiveFormat.detect(entry.item.name) == null && mediaType(entry.item.name).substringBefore('/') !in setOf("video", "audio")) {
            option(Glyph.FILE, msg(R.string.preview_as_text), msg(R.string.first_text_limit)) { launchFile(tab, entry, asText = true) }
        }
        option(Glyph.APPS, msg(R.string.open_with), msg(R.string.another_app)) { launchFile(tab, entry, choose = true) }
        if (file != null) option(Glyph.SHARE, msg(R.string.share_file)) { launchFile(tab, entry, true) }
    }
    at.favorite(entry)?.let { target ->
        favoriteAction(tab, listOf(target)) { label, action ->
            option(Glyph.STAR, label, color = ui.orange, action = action)
        }
    }
    if (at == Place.Favorites) favoriteParent(entry)?.let { parent ->
        option(Glyph.UP, msg(R.string.open_containing)) { go(tab, parent) }
    }
    if (at.canSelect()) {
        option(Glyph.COPY, msg(R.string.copy)) { copySelection(tab, false, listOf(entry)) }
        option(Glyph.MOVE, msg(R.string.cut)) { copySelection(tab, true, listOf(entry)) }
        option(Glyph.MULTI, msg(R.string.multi_select)) { tab.choosing = true; tab.selected.add(entry); render() }
        option(Glyph.ARCHIVE, msg(R.string.compress), msg(R.string.archive_formats)) { pack(tab, listOf(entry)) }
    }
    if (file != null) {
        option(Glyph.EDIT, msg(R.string.rename)) { renameEntry(at, entry) }
        option(Glyph.TRASH, msg(R.string.move_to_trash), "", ui.error) { confirmTrash(listOf(entry)) }
    } else if (at is Place.Share) {
        val profile = book.profile(at.id) ?: return@actions
        if (at.share.isNotEmpty()) {
            option(Glyph.EDIT, msg(R.string.rename), profile.name) { renameEntry(at, entry) }
            if (canDeleteRemote(at, listOf(entry))) {
                option(Glyph.TRASH, msg(R.string.delete), msg(R.string.remote_delete_hint), ui.error) {
                    confirmRemoteDelete(tab, at, listOf(entry))
                }
            }
        }
        if (!folder) {
            val remote = Remote(profile.server, at.share, child(at.path, entry.item.name))
            option(Glyph.DRIVE, msg(R.string.copy_to_downloads), msg(R.string.save_download)) {
                copyToDownloads(profile, at, entry.item)
            }
            option(Glyph.TUNE, msg(R.string.advanced_transfer), if (profile.isSmb) msg(R.string.speed_concurrency_hash) else msg(R.string.specify_hash)) {
                transferOptions(profile, remote, entry.item.size)
            }
        } else if (profile.isSmb) {
            val target = if (at.share.isEmpty()) Place.Share(at.id, entry.item.name, "")
                else at.copy(path = child(at.path, entry.item.name))
            option(Glyph.MOUNT, msg(R.string.mount_folder), msg(R.string.mount_hint), ui.violet) { mountFolder(tab, target) }
        }
    }
    option(Glyph.INFO, msg(R.string.properties)) {
        val path = file?.path ?: (at as? Place.Share)?.let { it.share + " / " + child(it.path, entry.item.name).replace("\\"," / ") }.orEmpty()
        val detail = listOf(path, if (folder) msg(R.string.folder) else formatSize(entry.item.size),
            if (entry.item.modified > 0) java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.DEFAULT, java.text.DateFormat.DEFAULT, AppText.locale).format(java.util.Date(entry.item.modified)) else "",
            if (at is Place.Share) book.profile(at.id)?.protocol?.title.orEmpty() else "").filter { it.isNotBlank() }.joinToString("\n\n")
        AlertDialog.Builder(this@fileOptions).setTitle(entry.item.name).setMessage(detail).setPositiveButton(msg(R.string.close), null).show()
    }
}

internal fun MainActivity.trashSelected(tab: Tab) = confirmTrash(tab.selected.filter { it.file != null })

internal fun MainActivity.confirmTrash(targets: List<Entry>) {
    if (targets.isEmpty()) { toast(msg(R.string.select_file)); return }
    val message = if (targets.size == 1) msg(R.string.trash_one, targets.first().item.name)
        else msg(R.string.trash_multiple, targets.size)
    confirm(msg(R.string.trash_question), message, msg(R.string.send_to_trash)) {
        localWork(msg(R.string.move_to_trash)) { progress ->
            for (entry in targets) {
                val file = entry.item.checkLocal(requireNotNull(entry.file))
                progress(file.name, 0)
                files.trash(file)
            }
        }
    }
}

internal fun MainActivity.chooseDestination(tab: Tab) = actions(msg(R.string.choose_target)) {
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
        option(Glyph.TABS, title(other.at), msg(R.string.open_tabs)) { workspace.select(other); refresh(other) }
    }
    option(Glyph.DRIVE, msg(R.string.local_files)) { open(Place.Device(primaryRoot)) }
    option(Glyph.DOWNLOAD, msg(R.string.downloads_folder)) { open(Place.Device(File(primaryRoot, android.os.Environment.DIRECTORY_DOWNLOADS))) }
    for (profile in book.profiles()) {
        option(Glyph.SERVER, profile.name, profile.protocol.title + " · " + profile.server) {
            open(Place.Share(profile.id, profile.firstShare, profile.firstFolder))
        }
    }
    option(Glyph.PLUS, msg(R.string.other_connections)) { open(Place.NetworkHome) }
}
