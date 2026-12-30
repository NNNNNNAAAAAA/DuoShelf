package cn.duoshelf

import android.app.AlertDialog
import android.os.Environment
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import java.io.File

internal fun MainActivity.pack(tab: Tab, entries: List<Entry>) {
    if (entries.isEmpty()) { toast(msg(R.string.select_files)); return }
    val clip = try { selection(tab.at, entries) } catch (e: Exception) { toast(e.explain()); return }
    archiveOptions(tab, clip, null)
}

internal fun MainActivity.archiveFile(tab: Tab, file: ViewerFile) {
    val clip = try {
        val remote = file.remote
        val source = if (remote != null) Storage(book.profile(requireNotNull(file.profile))
            ?: throw RemoteProblem(msg(R.string.reconnect_archive)), remote.share) else Storage()
        val path = file.local?.portablePath ?: "/" + requireNotNull(remote).path.replace('\\', '/')
        FileClip(source, listOf(Picked(path, file.item)), false)
    } catch (e: Exception) { toast(e.explain()); return }
    archiveOptions(tab, clip, file)
}

private fun MainActivity.archiveOptions(tab: Tab, clip: FileClip, archive: ViewerFile?) {
    val extract = archive != null
    val download = File(primaryRoot, Environment.DIRECTORY_DOWNLOADS)
    val current = (tab.at as? Place.Device)?.folder
    val destinations = (listOfNotNull(current, download) +
        workspace.tabs.mapNotNull { (it.at as? Place.Device)?.folder }).distinct()
    var target = destinations.first()
    var format = if (extract) requireNotNull(ArchiveFormat.detect(clip.name)) else ArchiveFormat.ZIP
    val initial = when {
        extract -> ArchiveFormat.stem(clip.name)
        clip.items.size > 1 -> msg(R.string.archive_default_name, clip.items.size)
        clip.items.first().item.folder -> clip.name
        else -> clip.name.substringBeforeLast('.').ifBlank { clip.name }
    }
    val screen = this
    val title = when {
        extract -> msg(R.string.extract_title, format.label)
        clip.items.size > 1 -> msg(R.string.compress_many, clip.items.size)
        else -> msg(R.string.compress_title, clip.name)
    }
    actions(title) {
        val panel = this
        var closed = false
        var busy = false
        val body = ui.column().apply { pad(6, 3) }
        root.put(body)
        val output = ui.input(if (extract) msg(R.string.extract_folder) else msg(R.string.archive_name), initial)
        val suffix = ui.label(format.suffix, 15, ui.accent, true)
        val password = ui.input(msg(R.string.archive_password), placeholder = if (extract) msg(R.string.password_if_any) else msg(R.string.set_password),
            type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        password.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        val masked = password.transformationMethod
        val passRow = ui.row()
        passRow.flex(password)
        val show = ui.link(msg(R.string.show)) {}.apply {
            isSaveEnabled = false
            setOnClickListener {
                val reveal = password.transformationMethod != null
                password.transformationMethod = if (reveal) null else masked
                password.setSelection(password.length())
                text = if (reveal) msg(R.string.hide) else msg(R.string.show)
            }
        }
        passRow.put(show, WRAP, left = 5)
        val hint = ui.label("", 12, ui.muted)
        fun updateHint() {
            hint.text = when {
                extract -> msg(R.string.extract_unique)
                !format.password -> msg(R.string.archive_plain)
                password.length() == 0 -> msg(R.string.archive_no_password)
                format == ArchiveFormat.ZIP -> msg(R.string.archive_zip_aes)
                else -> msg(R.string.archive_aes)
            }
        }
        if (!extract) password.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = updateHint()
        })
        fun updateFormat() {
            suffix.text = format.suffix
            passRow.visibility = if (format.password) View.VISIBLE else View.GONE
            password.transformationMethod = masked
            show.text = msg(R.string.show)
            if (!format.password) password.text.clear()
            updateHint()
        }
        updateFormat()
        if (archive != null) {
            body.put(ui.label(archive.item.name, 16, ui.ink, true).apply { maxLines = 2 })
            val detail = formatSize(archive.item.size) +
                (if (format == ArchiveFormat.RAR) " · " + msg(R.string.rar_single) else "") + if (!clip.source.local)
                " · " + msg(R.string.archive_cache_hint) else " · " + msg(R.string.keep_archive)
            body.put(ui.label(detail, 13, ui.muted), top = 5)
        } else {
            if (clip.items.size > 1) {
                val folders = clip.items.count { it.item.folder }
                val plain = clip.items.size - folders
                body.put(ui.row().apply {
                    flex(ui.label(listOfNotNull(
                        if (folders > 0) msg(R.string.folder_count, folders) else null,
                        if (plain > 0) msg(R.string.file_count, plain) else null
                    ).joinToString(" · "), 14, ui.accent, true))
                    put(ui.link(msg(R.string.review_selection)) {
                        screen.actions(msg(R.string.archive_selection)) {
                            val names = clip.items.take(300).joinToString("\n") { it.item.name + if (it.item.folder) "/" else "" }
                            val more = if (clip.items.size > 300) "\n" + msg(R.string.first_three_hundred) else ""
                            root.put(ui.label(names + more, 14).apply { pad(9, 8); setLineSpacing(dp(7).toFloat(), 1f) })
                        }
                    }, WRAP)
                })
            }
            body.put(ui.row().apply {
                val options = ArchiveFormat.entries.filter { it != ArchiveFormat.RAR }
                val buttons = options.map { option ->
                    ui.button(option.label, false) {}.apply { textSize = 13f; pad(3, 6) }
                }
                fun mark() {
                    for ((i, button) in buttons.withIndex()) {
                        val on = options[i] == format
                        button.background = ui.ripple(if (on) ui.primary else ui.mint, 13)
                        button.setTextColor(if (on) ui.onPrimary else ui.accent)
                        button.isSelected = on
                    }
                }
                for ((i, button) in buttons.withIndex()) {
                    flex(button, if (i == 0) 0 else 4)
                    button.setOnClickListener {
                        val choice = options[i]
                        fun select() {
                            format = choice
                            updateFormat()
                            mark()
                        }
                        if (!choice.password && password.length() > 0) {
                            screen.confirm(msg(R.string.switch_plain), msg(R.string.switch_erases_password, choice.label),
                                msg(R.string.clear_and_switch), ::select)
                        } else select()
                    }
                }
                mark()
            })
            if (!clip.source.local) body.put(ui.label(msg(R.string.archive_remote_hint), 13, ui.muted), top = 7)
        }
        body.put(ui.label(if (extract) msg(R.string.new_folder) else msg(R.string.archive_name), 13, ui.muted), top = 12)
        body.put(ui.row().apply {
            flex(output)
            if (!extract) put(suffix, WRAP, left = 8)
        }, top = 5)
        body.put(passRow, top = 9)
        val legacy = CheckBox(screen).apply {
            setText(R.string.archive_gbk_names)
            setTextColor(ui.ink)
            textSize = 14f
        }
        if (extract && format == ArchiveFormat.ZIP) body.put(legacy, top = 4)
        body.put(hint, top = 6)
        val path = ui.label(folderLabel(target), 13, ui.ink).apply { maxLines = 4 }
        body.put(ui.row().apply {
            flex(ui.label(msg(R.string.save_locally), 13, ui.muted))
            put(ui.link(msg(R.string.choose_location)) {
                screen.actions(msg(R.string.choose_local_location)) {
                    for (folder in destinations) {
                        val title = when (folder) {
                            current -> msg(R.string.current_folder)
                            download -> msg(R.string.downloads_folder)
                            else -> folder.name.ifEmpty { msg(R.string.device_storage) }
                        }
                        option(if (target == folder) Glyph.CHECK else Glyph.FOLDER, title, folderLabel(folder)) {
                            target = folder
                            path.text = folderLabel(folder)
                        }
                    }
                    if (canManage()) option(Glyph.DRIVE, msg(R.string.browse_local)) {
                        pickArchiveFolder(target) { folder ->
                            target = folder
                            path.text = folderLabel(folder)
                        }
                    }
                }
            }, WRAP)
        }, top = 5)
        body.put(path)
        onDismiss { closed = true; password.text.clear() }
        fun start(listOnly: Boolean) {
            if (busy) return
            if (!listOnly && !canManage()) {
                panel.done()
                requestStorage(tab.at)
                return
            }
            if (TransferService.current?.running == true) {
                toast(msg(R.string.task_running))
                return
            }
            val chosen = format
            val base = output.text.toString().trim()
            val name = if (extract || base.endsWith(chosen.suffix, true)) base else base + chosen.suffix
            try {
                require(base.isNotEmpty()) { msg(R.string.save_name_required) }
                ArchiveNames.part(name)
            } catch (e: IllegalArgumentException) { output.error = e.message; return }
            val key = CharArray(password.length()).also { password.text.getChars(0, it.size, it, 0) }
            val localFiles = files
            val location = target.portablePath
            val gbk = legacy.isChecked
            val control = Control()
            busy = true
            val waiting = if (listOnly) AlertDialog.Builder(screen).setTitle(msg(R.string.reading_archive))
                .setMessage(if (clip.source.local) clip.name else msg(R.string.cache_local_size, formatSize(clip.items.first().item.size)))
                .setNegativeButton(msg(R.string.stop)) { _, _ -> control.stop(Stop.CANCEL) }
                .setOnCancelListener { control.stop(Stop.CANCEL) }.show() else null
            Screen.background.execute {
                val task = runCatching {
                    val login = clip.source.login(book)
                    try {
                        ArchiveRequest(clip, location, localFiles, login, cacheDir, chosen, extract, name, key, gbk)
                    } catch (e: Throwable) {
                        login?.close()
                        throw e
                    }
                }.onFailure { key.fill('\u0000') }
                val listing = if (listOnly) task.mapCatching { it.use { request -> request.list(control) } } else null
                handler.post {
                    busy = false
                    waiting?.dismiss()
                    if (closed || !active || isDestroyed || isFinishing) {
                        task.getOrNull()?.close()
                        return@post
                    }
                    if (listing != null) {
                        if (control.reason == null) listing.onSuccess { archiveContents(it) }.onFailure { toast(it.explain()) }
                        return@post
                    }
                    val request = task.getOrElse { toast(it.explain()); return@post }
                    try {
                        TransferService.start(screen, request)
                    } catch (_: Exception) {
                        request.close()
                        toast(msg(R.string.start_task_failed))
                        return@post
                    }
                    panel.done()
                    tab.choosing = false
                    tab.selected.clear()
                    render()
                    askForNotices()
                    TransferActivity.launch(screen)
                }
            }
        }
        body.put(ui.row().apply {
            if (archive != null) {
                put(ui.iconButton(Glyph.OPEN, msg(R.string.open_with)) { panel.done(); openElsewhere(archive, choose = true) }, 46, 46)
                flex(ui.button(msg(R.string.list_archive), false) { start(true) }, 6)
            }
            flex(ui.button(if (extract) msg(R.string.start_extract) else msg(R.string.start_compress)) { start(false) }, if (extract) 6 else 0)
        }, top = 15)
    }
}

private fun MainActivity.archiveContents(list: ArchiveListing) = actions(msg(R.string.archive_contents)) {
    val extra = if (list.names.size < list.count) " · " + msg(R.string.list_limit, list.names.size) else ""
    root.put(ui.label(msg(R.string.entry_count, list.count) + " · " + formatSize(list.size) +
        (if (list.locked) " · " + msg(R.string.encrypted) else "") + extra, 13, ui.accent, true).apply { pad(9, 5) })
    root.put(ui.label(list.names.joinToString("\n") { it.take(220) }, 14, ui.ink).apply {
        setLineSpacing(dp(7).toFloat(), 1f)
        pad(9, 8)
    })
}
