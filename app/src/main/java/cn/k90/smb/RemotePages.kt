package cn.k90.smb

import android.app.AlertDialog
import android.graphics.Color
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import java.util.UUID

internal fun MainActivity.remotePage(tab: Tab): View = with(ui) {
    val root = page()
    root.put(header(tab, "远程连接", true, iconButton(Glyph.PLUS, "添加连接") { addProtocol(tab) }))
    val list = book.profiles()
    val saved = if (spread) column() else root
    val add = if (spread) column() else root
    if (spread) root.put(row().apply {
        gravity = Gravity.TOP
        flex(saved)
        flex(add, 16)
    })
    if (list.isNotEmpty()) {
        saved.put(section("我的服务器"), top = 14)
        saved.put(column().apply {
            background = shape(card, 18)
            pad(4, 5)
            list.forEach { put(connectionRow(tab, it)) }
        })
    }
    add.put(section("添加连接"), top = 13)
    add.put(column().apply {
        background = shape(card, 18)
        pad(4, 5)
        Protocol.entries.forEach { type ->
            put(actionRow(type.symbol(), type.title, type.caption, type.color(ui)) { connectionForm(tab, null, type) })
        }
    })
    if (list.isEmpty() && spread) saved.put(panel().apply {
        put(token(Glyph.SERVER), 46, 46)
        put(label("连接家中的 NAS", 18, ink, true), top = 15)
        put(label("输入服务器地址和账号，即可列出 SMB 共享。共享名可以留空。", 14, muted), top = 9)
        put(button("添加 SMB 连接") { connectionForm(tab, null, Protocol.SMB) }, top = 12)
    }, top = 16)
    saved.put(section("系统挂载", "管理") { showMounts(tab) }, top = 9)
    val mounts = book.mounts()
    if (mounts.isEmpty()) saved.put(label("进入任意 SMB 共享或子目录，点「挂载」即可在系统文件选择器中使用。", 13, muted))
    else mounts.forEach { saved.put(mountRow(tab, it), top = 5) }
    root.gap(12)
    scroll(root)
}

private fun Protocol.symbol() = when (this) {
    Protocol.SMB -> Glyph.SERVER
    Protocol.SFTP, Protocol.FTPS -> Glyph.LOCK
    Protocol.FTP -> Glyph.TABS
    else -> Glyph.WEB
}
private fun Protocol.color(ui: Ui) = when (this) {
    Protocol.SMB -> ui.accent
    Protocol.SFTP -> ui.violet
    Protocol.FTPS -> ui.green
    Protocol.DAVS -> ui.blue
    else -> ui.orange
}
internal fun MainActivity.addProtocol(tab: Tab) = actions("选择连接方式") {
    Protocol.entries.forEach { type ->
        option(type.symbol(), type.title, type.caption, type.color(ui)) { connectionForm(tab, null, type) }
    }
}

internal fun MainActivity.connectionRow(tab: Tab, p: Profile): View = with(ui) {
    val goto = { openProfile(tab, p) }
    fun more() = actions(p.name) {
        option(Glyph.OPEN, "打开连接", p.server.toString()) { openProfile(tab, p) }
        option(Glyph.TABS, "在新标签打开") { openProfile(workspace.newTab(), p); render() }
        if (p.isSmb) {
            option(Glyph.SERVER, "列出全部共享") { go(tab, Place.Share(p.id, "", "")) }
            option(Glyph.FOLDER, "按名称打开共享") { manualShare(tab, p) }
        }
        option(Glyph.EDIT, "编辑连接", "更改连接需要重新输入密码") { connectionForm(tab, p) }
        if (book.ready(p.id)) option(Glyph.CLOSE, "退出登录", "移除保存的密码，并卸载此连接的共享") {
            confirm("退出登录？", "保留服务器地址和用户名。正在读取的任务请先暂停。", "退出登录") { forget(p, false) }
        }
        option(Glyph.TRASH, "移除连接", "不会修改服务器文件", error) {
            confirm("移除连接？", "将同时移除该连接的密码、系统挂载和收藏。服务器文件不受影响。", "移除") { forget(p, true) }
        }
    }
    row().apply {
        val info = p.protocol.title + "   ·   " + p.server + if (book.ready(p.id)) "" else "   ·   待登录"
        flex(actionRow(p.protocol.symbol(), p.name, info, p.protocol.color(ui), false, goto).apply {
            setOnLongClickListener { more(); true }
        })
        put(iconButton(Glyph.MORE, "连接选项 " + p.name) { more() }, 44, 44)
    }
}

private fun MainActivity.forget(p: Profile, remove: Boolean) {
    if (TransferService.current?.let { it.running && it.request.uses(p.id) } == true) {
        toast("请先结束使用此连接的传输")
        return
    }
    book.disconnect(p.id, remove)
    workspace.tabs.forEach { tab ->
        if ((tab.at as? Place.Share)?.id == p.id) tab.enter(Place.NetworkHome, false)
        tab.history.removeAll { (it.at as? Place.Share)?.id == p.id }
    }
    if (workspace.clip?.source?.profile?.id == p.id) workspace.clip = null
    render()
}

private fun MainActivity.openProfile(tab: Tab, p: Profile) {
    if (book.ready(p.id)) go(tab, Place.Share(p.id, p.firstShare, p.firstFolder))
    else connectionForm(tab, p)
}

internal fun MainActivity.manualShare(tab: Tab, p: Profile) {
    prompt("打开共享", "", "共享名，例如 downloads") { value ->
        if (validName(value)) go(tab, Place.Share(p.id, value, ""))
        else toast("共享名无效")
    }
}

internal fun MainActivity.connectionForm(tab: Tab, previous: Profile?, type: Protocol = previous?.protocol ?: Protocol.SMB,
                                         after: (() -> Unit)? = null) = with(ui) {
    if (previous != null && TransferService.current?.let { it.running && it.request.uses(previous.id) } == true) {
        toast("请先结束使用此连接的传输")
        return@with
    }
    val form = Actions(this@connectionForm, if (previous != null) "连接 " + previous.name else type.title)
    val inputs = column().apply { pad(9, 3) }
    form.root.put(inputs)
    val smb = type == Protocol.SMB
    inputs.put(label(when {
        smb -> "登录后自动列出共享，无需指定文件夹。"
        type.isPlain -> "此协议会明文传输账户和内容。仅在可信网络内使用。"
        else -> type.caption
    }, 13, if (type.isPlain) orange else muted))
    val host = input("服务器地址", previous?.server?.host.orEmpty(),
        "IP、主机名或完整地址", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    val port = input("端口", (previous?.server?.port ?: type.port).toString(), type.port.toString(), InputType.TYPE_CLASS_NUMBER)
    val textMode = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    val user = input("用户名", previous?.user.orEmpty(), if (smb) "Windows 账户" else "用户名", textMode)
    val pass = input("密码", "", "请输入密码", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    pass.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    val displayName = input("连接名称", previous?.name.orEmpty(), "选填，默认用服务器地址")
    val domain = input("域", previous?.domain.orEmpty(), "选填", textMode)
    val folder = input("起始路径", previous?.root?.replace('\\', '/').orEmpty(),
        if (smb) "留空列出共享，也可填 downloads" else "选填，例如 /dav", textMode)
    fun field(title: String, edit: EditText) = column().apply {
        put(label(title, 13, ink, true))
        put(edit, top = 6)
    }
    inputs.put(row().apply {
        flex(field("服务器地址", host))
        put(field("端口", port), 86, left = 9)
    }, top = 16)
    inputs.put(field("用户名", user), top = 13)
    inputs.put(field("密码", pass), top = 13)
    val extra = column().apply {
        put(field("连接名称", displayName))
        if (smb) put(field("域", domain), top = 12)
        put(field(if (smb) "共享或子目录（可选）" else "起始路径", folder), top = 12)
        visibility = if (previous != null || type == Protocol.DAV || type == Protocol.DAVS) View.VISIBLE else View.GONE
    }
    val expand = link("更多选项  ＋") {}
    fun toggle() { expand.text = if (extra.visibility == View.GONE) "更多选项  ＋" else "收起选项  −" }
    toggle()
    expand.setOnClickListener {
        extra.visibility = if (extra.visibility == View.GONE) View.VISIBLE else View.GONE
        toggle()
    }
    inputs.put(expand, WRAP)
    inputs.put(extra)
    val remember = CheckBox(ctx).apply {
        setTextColor(ink)
        text = "在此设备加密保存密码"
        textSize = 14f
        isChecked = previous?.saved == true
        isSaveEnabled = false
        minimumHeight = dp(48)
    }
    inputs.put(remember, top = 6)
    val errorLabel = label("", 13, ui.error).apply { visibility = View.GONE }
    inputs.put(errorLabel, top = 6)
    val dismissed = java.util.concurrent.atomic.AtomicBoolean()
    form.onDismiss { dismissed.set(true); pass.text.clear() }
    val controls = listOf(host, port, user, pass, folder, domain, displayName, remember, expand)
    val submit = button("连接并保存") {}
    inputs.put(submit, top = 10)
    val manual = link("指定共享名") { extra.visibility = View.VISIBLE; toggle(); folder.requestFocus() }
    manual.visibility = View.GONE
    if (smb) inputs.put(manual)
    inputs.gap(6)
    fun fail(message: String) {
        controls.forEach { it.isEnabled = true }
        submit.isEnabled = true
        submit.text = "连接并保存"
        errorLabel.visibility = View.VISIBLE
        errorLabel.text = message
        if (smb) manual.visibility = View.VISIBLE
    }
    fun connect(pinned: String? = null) {
        if (!submit.isEnabled || dismissed.get()) return
        try {
            val (server, path) = Address.parse(host.text.toString(), type, port.text.toString(), folder.text.toString())
            val principal = user.text.toString().trim()
            val account = if (smb) principal.substringAfterLast('\\') else principal
            require(account.isNotBlank()) { "请输入用户名" }
            val realm = if (smb) domain.text.toString().trim().ifEmpty { principal.substringBeforeLast('\\', "") } else ""
            val pin = pinned ?: previous?.takeIf { it.server == server }?.pin.orEmpty()
            val p = Profile(previous?.id ?: UUID.randomUUID().toString(),
                displayName.text.toString().trim().ifEmpty { server.host }, server, account, realm, path, pin, remember.isChecked)
            val secret = CharArray(pass.length())
            TextUtils.getChars(pass.text, 0, pass.length(), secret, 0)
            val login = Login(server, account, realm, secret, pin)
            val destination = Place.Share(p.id, p.firstShare, p.firstFolder)
            controls.forEach { it.isEnabled = false }
            manual.visibility = View.GONE
            submit.isEnabled = false
            submit.text = "正在连接…"
            errorLabel.visibility = View.GONE
            async({
                login.use {
                    val listing = Network.list(it, p.firstShare, p.firstFolder)
                    if (dismissed.get() || isFinishing || isDestroyed) throw Stopped()
                    book.remember(p, it)
                    listing
                }
            }) { result ->
                if (dismissed.get()) return@async
                result.onSuccess {
                    pass.text.clear()
                    form.done()
                    if (after != null && previous != null && previous.aad.contentEquals(p.aad)) after()
                    else showFiles(tab, destination, it)
                }.onFailure { e ->
                    fail(e.explain())
                    if (e is HostIdentity && !e.changed && active) {
                        AlertDialog.Builder(ctx).setTitle("核对 SSH 主机指纹")
                            .setMessage(server.toString() + "\n\n" + e.fingerprint + "\n\n请与服务器提供的指纹核对。确认后，该连接仅信任这把主机密钥。")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("指纹一致") { _, _ -> connect(e.fingerprint) }.show()
                    }
                }
            }
        } catch (e: Exception) { fail(e.explain()) }
    }
    submit.setOnClickListener { connect() }
    pass.setOnEditorActionListener { _, action, _ ->
        if (action == EditorInfo.IME_ACTION_DONE) { connect(); true } else false
    }
    form.show()
}

internal fun MainActivity.mountFolder(tab: Tab, place: Place.Share) {
    val profile = book.profile(place.id) ?: return
    if (!profile.isSmb || place.share.isEmpty()) return
    val mounted = book.mounts().firstOrNull {
        it.profile == place.id && it.share == place.share && it.path == place.path
    }
    if (mounted != null) { unmount(mounted); return }
    val detail = place.share + if (place.path.isEmpty()) "" else " / " + place.path.replace("\\"," / ")
    confirm("挂载到系统文件", detail + "\n\n在 Android 文件选择器中显示为只读位置。支持该接口的应用可按需读取你选中的文件。" +
        if (!profile.saved) "\n\n当前未保存密码，进程结束后需重新登录。" else "", "只读挂载") {
        runCatching { book.mount(profile, place.share, place.path) }
            .onSuccess { toast("已挂载，可在系统文件选择器中打开"); render() }
            .onFailure { toast(it.explain()) }
    }
}

private fun MainActivity.unmount(mount: Mount) {
    confirm("卸载 " + mount.title + "？", "系统文件选择器将不再提供此位置。远端文件保持原样。", "卸载") {
        book.unmount(mount.id)
        render()
    }
}

private fun MainActivity.mountRow(tab: Tab, m: Mount) = with(ui) {
    row().apply {
        background = shape(card, 15)
        flex(actionRow(Glyph.MOUNT, m.title,
            (book.profile(m.profile)?.name ?: "") + if (book.ready(m.profile)) "   ·   只读" else "   ·   待登录", violet, false) {
            go(tab, Place.Share(m.profile, m.share, m.path))
        })
        put(iconButton(Glyph.EJECT, "卸载 " + m.title) { unmount(m) }, 45, 45)
    }
}

internal fun MainActivity.showMounts(tab: Tab) = actions("系统挂载") {
    root.put(ui.label("只读接入 Android 文件选择器。进入 SMB 共享或子目录后可挂载当前位置。", 14, ui.muted)
        .apply { pad(10, 9) })
    for (m in book.mounts()) {
        option(Glyph.EJECT, "卸载 " + m.title, book.profile(m.profile)?.name.orEmpty(), ui.violet) { unmount(m) }
    }
    option(Glyph.SERVER, "浏览远程连接") { go(tab, Place.NetworkHome) }
}
