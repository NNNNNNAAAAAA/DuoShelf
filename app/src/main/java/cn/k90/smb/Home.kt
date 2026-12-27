package cn.k90.smb

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import java.io.File

private data class Shortcut(val title: String, val icon: Glyph, val color: Int, val place: Place)

internal fun MainActivity.section(title: String, action: String? = null, onClick: () -> Unit = {}) = with(ui) {
    row().apply {
        minimumHeight = dp(38)
        flex(label(title, 17, ink, true), 1)
        if (action != null) put(link(action, accent, onClick), WRAP)
    }
}

private fun MainActivity.storageCard(tab: Tab, volume: Volume) = with(ui) {
    val example = (applicationContext as? PrivateStorage)?.privateVolume == volume.root
    val total = if (example) 128L * 1024 * MIB else volume.root.totalSpace
    val free = if (example) 56L * 1024 * MIB else volume.root.usableSpace
    val used = if (total > 0) ((total - free) * 1.0 / total).toFloat().coerceIn(0f, 1f) else 0f
    panel(hero).apply {
        background = ripple(hero, 21)
        put(row().apply {
            put(icon(Glyph.DRIVE, bright), 23, 23)
            flex(label(volume.name, 16, Color.WHITE, true), 9)
            put(label(if (total > 0) "已用 " + (used * 100).toInt() + "%" else "打开", 13, pale, true), WRAP)
            put(icon(Glyph.NEXT, pale), 18, 18, left = 5)
        })
        if (total > 0) {
            put(row().apply {
                put(label(formatSize(free), 25, Color.WHITE, true), WRAP)
                flex(label("可用  /  " + formatSize(total), 13, pale), 10)
            }, top = 14)
            put(row().apply {
                background = shape(0x33FFFFFF, 5)
                put(View(ctx).apply { background = shape(if (used >= .95f) 0xFFFFB46F.toInt() else bright, 5) },
                    0, 7, used)
                put(View(ctx), 0, 7, 1 - used)
            }, top = 13)
        }
        press { go(tab, Place.Device(volume.root)) }
    }
}

internal fun MainActivity.homePage(tab: Tab): View = with(ui) {
    val root = page()
    root.put(header(tab, if (wide) "文件管理" else "双栖文件",
        extra = iconButton(Glyph.TUNE, "设置") { preferences() }))
    val home = if (spread) column() else root
    val remote = if (spread) column() else root
    if (spread) root.put(row().apply {
        gravity = Gravity.TOP
        flex(home)
        flex(remote, 18)
    })
    val list = volumes()
    home.put(storageCard(tab, list.first()), top = 16)
    list.drop(1).forEach { volume ->
        home.put(actionRow(Glyph.DRIVE, volume.name, formatSize(volume.root.usableSpace) + " 可用", blue) {
            go(tab, Place.Device(volume.root))
        }.apply { background = ripple(card, 16) }, top = 9)
    }
    val cols = homeColumns
    val shots = listOf(
        Shortcut("下载", Glyph.DOWNLOAD, blue, Place.Device(File(primaryRoot, Environment.DIRECTORY_DOWNLOADS))),
        Shortcut("图片", Glyph.IMAGE, green, Place.Kind(Category.PICTURES)),
        Shortcut("视频", Glyph.MOVIE, violet, Place.Kind(Category.VIDEO)),
        Shortcut("音频", Glyph.MUSIC, rose, Place.Kind(Category.AUDIO)),
        Shortcut("文档", Glyph.FILE, sky, Place.Kind(Category.DOCS)),
        Shortcut("压缩包", Glyph.ARCHIVE, orange, Place.Kind(Category.ARCHIVES)),
        Shortcut("安装包", Glyph.APPS, green, Place.Kind(Category.PACKAGES)),
        Shortcut("收藏", Glyph.STAR, orange, Place.Favorites))
    home.put(column().apply {
        background = shape(card, 21)
        pad(6, 8)
        shots.chunked(cols).forEach { group ->
            put(row().apply {
                group.forEach { shot ->
                    flex(column().apply {
                        gravity = Gravity.CENTER
                        pad(1, 10)
                        background = ripple(Color.TRANSPARENT, 15)
                        put(token(shot.icon, shot.color), 41, 41)
                        put(label(shot.title, 13, ink, true), WRAP, top = 6)
                        press { go(tab, shot.place) }
                    })
                }
                repeat(cols - group.size) { flex(View(ctx)) }
            })
        }
    }, top = 13)
    home.put(row().apply {
        flex(actionRow(Glyph.CLOCK, "最近文件", "", sky, false) {
            go(tab, Place.Kind(Category.RECENT))
        }.apply { background = ripple(card, 16) })
        flex(actionRow(Glyph.SPLIT, if (workspace.pair == null) "双栏浏览" else "收起双栏", "", accent, false) {
            workspace.select(tab)
            workspace.dual()
            refreshAll()
        }.apply { background = ripple(card, 16) }, 10)
    }, top = 12)
    Updates.offered(this@homePage)?.let { latest ->
        remote.put(actionRow(Glyph.DOWNLOAD, "发现新版本  " + latest.name,
            if (Updates.ready(ctx,latest)) "更新包已下载，点按安装" else "查看更新内容",accent) {
            UpdateActivity.open(ctx)
        }.apply { background = ripple(mint,17) },top=13)
    }
    val profiles = book.profiles()
    remote.put(section("远程连接", if (profiles.isEmpty()) "添加" else "全部") {
        if (profiles.isEmpty()) addProtocol(tab) else go(tab, Place.NetworkHome)
    }, top = 8)
    remote.put(column().apply {
        background = shape(card, 19)
        pad(4, 4)
        if (profiles.isEmpty()) {
            put(actionRow(Glyph.SERVER, "Windows / NAS", "SMB 2 · SMB 3   /   自动列出共享", accent) {
                connectionForm(tab, null, Protocol.SMB)
            })
            put(actionRow(Glyph.WEB, "其他服务器", "SFTP · FTPS · FTP · WebDAV", blue) { addProtocol(tab) })
        } else {
            profiles.take(3).forEach { put(connectionRow(tab, it)) }
            put(actionRow(Glyph.PLUS, "添加连接", "", accent, false) { addProtocol(tab) })
        }
    })
    val record = workspace.pending
    if (record != null && TransferService.current?.running != true) {
        remote.put(actionRow(Glyph.CLOCK, "继续传输", record.remote.name, orange) { resume(record, tab) }
            .apply { background = ripple(card, 18) }, top = 12)
    }
    remote.put(row().apply {
        flex(actionRow(Glyph.MOUNT, "挂载管理", "", violet, false) { showMounts(tab) }.apply { background = ripple(card, 16) })
        flex(actionRow(Glyph.TRASH, "回收站", "", muted, false) { go(tab, Place.Bin) }.apply { background = ripple(card, 16) }, 10)
    }, top = 12)
    if (tv && spread) remote.put(panel().apply {
        put(row().apply {
            put(icon(Glyph.SPLIT), 21, 21)
            flex(label("遥控器操作", 15, ink, true), 9)
        })
        put(label("文件列表按右键打开操作栏，上下选择，确认执行。左键返回原来位置，菜单键也能打开操作栏。", 13, muted), top = 9)
        put(button("打开窗口管理", false) { showWindows() }, top = 12)
    }, top = 13)
    root.gap(12)
    val view = scroll(root)
    view.setOnScrollChangeListener { _, _, y, _, _ -> tab.index = y }
    view.post { view.scrollTo(0, tab.index) }
    view
}

internal fun MainActivity.preferences() = actions("文件管理设置") {
    option(Glyph.FOLDER, if (hidden) "隐藏点开头的文件" else "显示隐藏文件",
        if (hidden) "当前显示隐藏项目" else "当前不显示隐藏项目") {
        settings.edit().putBoolean("hidden", !hidden).apply()
        refreshAll()
    }
    option(Glyph.REFRESH, if (liveRefresh) "关闭目录自动刷新" else "开启目录自动刷新",
        if (liveRefresh) "已开启 · 仅在前台检查当前目录，保留定位" else "已关闭 · 可在目录菜单手动刷新") {
        settings.edit().putBoolean("liveRefresh", !liveRefresh).apply()
        directories.sync()
        toast(if (liveRefresh) "已开启目录自动刷新" else "已关闭目录自动刷新")
    }
    val preview = settings.getBoolean("thumbnails",true)
    option(Glyph.IMAGE, if (preview) "关闭本机缩略图" else "显示本机缩略图",
        "图片与视频预览只在本机生成") {
        settings.edit().putBoolean("thumbnails", !preview).apply()
        if (preview) LocalPreview.clear()
        render()
    }
    val policies = linkedMapOf("auto" to "仅非计费网络", "always" to "所有网络", "off" to "不自动读取")
    val policy = settings.getString("remoteImages", "auto")
    option(Glyph.IMAGE, "远程图片缩略图", policies[policy].orEmpty() + " · 仅在内存缓存") {
        actions("远程图片缩略图") {
            for ((key, title) in policies) option(if (key == policy) Glyph.CHECK else Glyph.IMAGE, title) {
                settings.edit().putString("remoteImages", key).apply()
                RemoteThumbnail.clear()
                render()
            }
            root.put(ui.label("按需读取可见图片，单张最多 4 MiB。较大的 JPEG 尝试读取内嵌缩略图。关闭后仍可点开图片。", 13, ui.muted)
                .apply { pad(9, 8) })
        }
    }
    option(Glyph.DRIVE, "本机文件权限", if (canManage()) "已允许管理本机文件" else if (android.os.Build.VERSION.SDK_INT < 29) "管理和保存文件需要授权" else "单文件复制到 Download 免授权") {
        if (!canManage()) requestStorage(Place.Device(primaryRoot))
        else startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.net.Uri.parse("package:$packageName")))
    }
    option(Glyph.MOUNT, "系统挂载", "将 SMB 共享加入 Android 文件选择器") { showMounts(workspace.current) }
    option(Glyph.TABS, "多窗口与双栏") { showWindows() }
    val current = packageManager.getPackageInfo(packageName,0).versionName.orEmpty()
    option(Glyph.DOWNLOAD, "版本与更新", "当前 " + current + "   ·   GitHub Releases") { UpdateActivity.open(this@preferences) }
    option(Glyph.INFO, "关于双栖文件", "本机和远端   ·   双向传输") {
        android.app.AlertDialog.Builder(this@preferences).setTitle("双栖文件")
            .setMessage("支持 SMB 2 / 3、SFTP、FTP、FTPS 和 WebDAV。\n\n长按文件或目录可复制、剪切和多选。打开本机或远端目标目录后粘贴。窗口按钮可创建标签或开启双栏，电视列表按右键可直接操作，左键回到原行。\n\nSMB 挂载使用 Android 文档接口，支持按需读取。未选择保存的密码仅保留在进程内。")
            .setPositiveButton("知道了", null).show()
    }
}

internal fun MainActivity.tasksPage(tab: Tab): View = with(ui) {
    val root = page()
    val history = History(this@tasksPage)
    val entries = history.entries()
    root.put(header(tab, "传输中心", true))
    val job = TransferService.current
    val record = workspace.pending
    if (job != null && job.view().phase != Phase.COMPLETE) {
        val p = job.view()
        root.put(actionRow(Glyph.TASKS, job.phaseTitle(p) + " · " + job.request.name,
            job.request.route + if (p.phase.terminal) "   ·   " + p.info else "   ·   查看详情",
            if (p.phase == Phase.FAILED || p.phase == Phase.RETAINED) orange else accent) {
            TransferActivity.launch(this@tasksPage)
        }.apply { background = ripple(card, 16) }, top = 14)
    }
    if (record != null && job?.running != true) {
        root.put(panel().apply {
            put(badge("等待续传"), WRAP)
            put(label(record.remote.name, 16, ink, true), top = 13)
            put(label(formatSize(record.completed()) + " / " + formatSize(record.stamp.size), 14, muted), top = 9)
            put(row().apply {
                flex(button("继续传输") { resume(record, tab) })
                flex(button("丢弃断点", false, true) {
                    confirm("丢弃断点？", "仅移除本次未完成的临时文件。", "丢弃") {
                        if (TransferService.current?.running != true) async({ store.discard(record) }) {
                            it.onFailure { error -> toast(error.explain()) }.onSuccess { TransferService.dismiss(); readPending() }
                        }
                    }
                }, 10)
            }, top = 14)
        }, top = 14)
    }
    if (workspace.broken) root.put(button("清理损坏的断点记录", false, true) {
        confirm("清理断点？", "只移除无法读取的记录。无法确定归属的临时条目会保留。", "清理") {
            if (TransferService.current?.running != true) async({ store.forgetBroken() }) { readPending() }
        }
    }, top = 14)
    root.put(section("已完成", if (entries.isEmpty()) null else "清空记录") {
        confirm("清空记录？", "源文件和目标文件都会保留。", "清空") { history.clear(); render() }
    }, top = 14)
    if (entries.isEmpty()) root.put(panel().apply {
        gravity = Gravity.CENTER
        put(token(Glyph.TASKS), 50, 50)
        put(label("还没有完成的传输", 16, ink, true), WRAP, top = 12)
        put(label("长按复制或剪切，在本机或远端目录粘贴", 13, muted), WRAP, top = 7)
        put(row().apply {
            flex(button("本机文件", false) { go(tab, Place.Device(primaryRoot)) })
            flex(button("远程连接", false) { go(tab, Place.NetworkHome) }, 8)
        }, top = 18)
    })
    else root.put(column().apply {
        background = shape(card, 18)
        pad(4)
        for (row in entries) {
            val operation = row.optString("operation", "复制")
            val route = row.getString("protocol")
            val size = row.getLong("size")
            val caption = operation + "   ·   " + route + if (size == 0L && operation == "移动") "" else "   ·   " + formatSize(size)
            val rate = row.getDouble("rate")
            put(actionRow(if (operation.contains("核对")) Glyph.INFO else Glyph.CHECK, row.getString("name"), caption) {
                val hash = row.optString("hash")
                val profile = row.optString("profile")
                val folder = row.optString("folder")
                val local = File(folder.ifEmpty { File(primaryRoot, "Download").path })
                val dest = row.optString("destination", local.path)
                val details = listOf(
                    caption, "保存到  " + dest,
                    row.optString("plan") + if (rate > 0) "   ·   " + speed(rate) + " MB/s" else "",
                    row.optString("note"),
                    if (hash.isNotEmpty()) "SHA-256\n" + hash else ""
                ).filter { it.isNotBlank() }.joinToString("\n\n")
                val dialog = android.app.AlertDialog.Builder(ctx).setTitle(row.getString("name"))
                    .setMessage(details)
                    .setPositiveButton("打开目录") { _, _ ->
                        if (profile.isEmpty()) go(tab, Place.Device(local))
                        else go(tab, Place.Share(profile, row.getString("share"), folder.removePrefix("/").replace('/', '\\')))
                    }.setNegativeButton("关闭", null)
                if (hash.isNotEmpty()) dialog.setNeutralButton("复制摘要") { _, _ ->
                    getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(
                        android.content.ClipData.newPlainText("SHA-256", hash))
                }
                dialog.show()
            })
        }
    })
    scroll(root)
}

internal fun MainActivity.resume(record: Record, tab: Tab) {
    val candidates = book.profiles().filter { it.server == record.remote.server }
    val p = candidates.firstOrNull { it.id == record.profileId } ?: candidates.singleOrNull()
    if (p == null && candidates.size > 1) {
        actions("选择原连接账户") {
            for (account in candidates) option(Glyph.SERVER, account.name, account.user) {
                resume(record.copy(profileId = account.id), tab)
            }
        }
        return
    }
    if (p == null) {
        toast("请先添加原服务器连接")
        addProtocol(tab)
        return
    }
    val start = { TransferActivity.launch(this, Selection(p.id, record.remote, record.stamp.size,
        record.plan, record.expected, record.localFolder())) }
    if (book.ready(p.id)) start() else connectionForm(tab, p, p.protocol) { start() }
}
