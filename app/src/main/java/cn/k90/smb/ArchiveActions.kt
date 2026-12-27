package cn.k90.smb

import android.app.AlertDialog
import android.os.Environment
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import java.io.File

internal fun MainActivity.pack(tab: Tab, entries: List<Entry>) {
    if (entries.isEmpty()) { toast("请先选择文件或文件夹"); return }
    val clip = try { selection(tab.at, entries) } catch (e: Exception) { toast(e.explain()); return }
    archiveOptions(tab, clip, null)
}

internal fun MainActivity.archiveFile(tab: Tab, file: ViewerFile) {
    val clip = try {
        val remote = file.remote
        val source = if (remote != null) Storage(book.profile(requireNotNull(file.profile))
            ?: throw RemoteProblem("请重新连接后打开压缩包"), remote.share) else Storage()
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
        clip.items.size > 1 -> "归档 " + clip.items.size + " 项"
        clip.items.first().item.folder -> clip.name
        else -> clip.name.substringBeforeLast('.').ifBlank { clip.name }
    }
    val screen = this
    actions(if (extract) "解压 " + format.label else "压缩 " + clip.name) {
        val panel = this
        var closed = false
        var busy = false
        val body = ui.column().apply { pad(6, 3) }
        root.put(body)
        val output = ui.input(if (extract) "解压文件夹名" else "压缩包名称", initial)
        val suffix = ui.label(format.suffix, 15, ui.accent, true)
        val password = ui.input("压缩包密码", placeholder = if (extract) "密码（如有）" else "设置密码（可选）",
            type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        password.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        val masked = password.transformationMethod
        val passRow = ui.row()
        passRow.flex(password)
        val show = ui.link("显示") {}.apply {
            isSaveEnabled = false
            setOnClickListener {
                val reveal = password.transformationMethod != null
                password.transformationMethod = if (reveal) null else masked
                password.setSelection(password.length())
                text = if (reveal) "隐藏" else "显示"
            }
        }
        passRow.put(show, WRAP, left = 5)
        val hint = ui.label("", 12, ui.muted)
        fun updateHint() {
            hint.text = when {
                extract -> "创建独立文件夹，重名时自动编号"
                !format.password -> "此格式不支持加密。同名时自动编号"
                password.length() == 0 -> "密码留空将不加密。设置密码后仍可看到文件名"
                format == ArchiveFormat.ZIP -> "将用 AES 加密内容，文件名仍可见。中文密码跨设备使用建议选 7z"
                else -> "将用 AES 加密内容，文件名仍可见。密码仅用于本次任务"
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
            show.text = "显示"
            if (!format.password) password.text.clear()
            updateHint()
        }
        updateFormat()
        if (archive != null) {
            body.put(ui.label(archive.item.name, 16, ui.ink, true).apply { maxLines = 2 })
            val detail = formatSize(archive.item.size) +
                (if (format == ArchiveFormat.RAR) " · RAR4 / RAR5 单卷" else "") + if (!clip.source.local)
                " · 查看清单或解压会将整个包暂存到本机，完成后清理" else " · 保留原压缩包"
            body.put(ui.label(detail, 13, ui.muted), top = 5)
        } else {
            if (clip.items.size > 1) {
                val folders = clip.items.count { it.item.folder }
                val plain = clip.items.size - folders
                body.put(ui.row().apply {
                    flex(ui.label(listOfNotNull(
                        if (folders > 0) folders.toString() + " 个文件夹" else null,
                        if (plain > 0) plain.toString() + " 个文件" else null
                    ).joinToString(" · "), 14, ui.accent, true))
                    put(ui.link("核对选择") {
                        screen.actions("本次压缩") {
                            val names = clip.items.take(300).joinToString("\n") { it.item.name + if (it.item.folder) "/" else "" }
                            val more = if (clip.items.size > 300) "\n…仅显示前 300 项" else ""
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
                            screen.confirm("改用不加密的格式？", choice.label + " 不支持密码。切换会清空已输入的密码，生成的压缩包将不加密。",
                                "清空并切换", ::select)
                        } else select()
                    }
                }
                mark()
            })
            if (!clip.source.local) body.put(ui.label("远程文件只读，压缩包保存到本机", 13, ui.muted), top = 7)
        }
        body.put(ui.label(if (extract) "新建文件夹" else "压缩包名称", 13, ui.muted), top = 12)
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
            flex(ui.label("保存到本机", 13, ui.muted))
            put(ui.link("选择位置") {
                screen.actions("选择本机位置") {
                    for (folder in destinations) {
                        val title = when (folder) {
                            current -> "当前目录"
                            download -> "下载目录"
                            else -> folder.name.ifEmpty { "本机存储" }
                        }
                        option(if (target == folder) Glyph.CHECK else Glyph.FOLDER, title, folderLabel(folder)) {
                            target = folder
                            path.text = folderLabel(folder)
                        }
                    }
                    if (canManage()) option(Glyph.DRIVE, "浏览本机文件夹") {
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
                toast("当前有任务运行，请完成后重试")
                return
            }
            val chosen = format
            val base = output.text.toString().trim()
            val name = if (extract || base.endsWith(chosen.suffix, true)) base else base + chosen.suffix
            try {
                require(base.isNotEmpty()) { "请输入保存名称" }
                ArchiveNames.part(name)
            } catch (e: IllegalArgumentException) { output.error = e.message; return }
            val key = CharArray(password.length()).also { password.text.getChars(0, it.size, it, 0) }
            val localFiles = files
            val location = target.portablePath
            val gbk = legacy.isChecked
            val control = Control()
            busy = true
            val waiting = if (listOnly) AlertDialog.Builder(screen).setTitle("正在读取压缩包")
                .setMessage(if (clip.source.local) clip.name else "暂存到本机 · " + formatSize(clip.items.first().item.size))
                .setNegativeButton("停止") { _, _ -> control.stop(Stop.CANCEL) }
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
                        toast("无法启动任务，请检查传输中心和系统限制")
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
                put(ui.iconButton(Glyph.OPEN, "打开方式") { panel.done(); openElsewhere(archive, choose = true) }, 46, 46)
                flex(ui.button("查看清单", false) { start(true) }, 6)
            }
            flex(ui.button(if (extract) "开始解压" else "开始压缩") { start(false) }, if (extract) 6 else 0)
        }, top = 15)
    }
}

private fun MainActivity.archiveContents(list: ArchiveListing) = actions("压缩包清单") {
    val extra = if (list.names.size < list.count) " · 仅展示前 " + list.names.size + " 项" else ""
    root.put(ui.label(list.count.toString() + " 项 · " + formatSize(list.size) +
        (if (list.locked) " · 已加密" else "") + extra, 13, ui.accent, true).apply { pad(9, 5) })
    root.put(ui.label(list.names.joinToString("\n") { it.take(220) }, 14, ui.ink).apply {
        setLineSpacing(dp(7).toFloat(), 1f)
        pad(9, 8)
    })
}
