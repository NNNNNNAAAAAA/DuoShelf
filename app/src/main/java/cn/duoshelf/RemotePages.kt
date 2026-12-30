package cn.duoshelf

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
    root.put(header(tab, msg(R.string.connections), true, iconButton(Glyph.PLUS, msg(R.string.add_connection)) { addProtocol(tab) }))
    val list = book.profiles()
    val saved = if (spread) column() else root
    val add = if (spread) column() else root
    if (spread) root.put(row().apply {
        gravity = Gravity.TOP
        flex(saved)
        flex(add, 16)
    })
    if (list.isNotEmpty()) {
        saved.put(section(msg(R.string.my_servers)), top = 14)
        saved.put(column().apply {
            background = shape(card, 18)
            pad(4, 5)
            list.forEach { put(connectionRow(tab, it)) }
        })
    }
    add.put(section(msg(R.string.add_connection)), top = 13)
    add.put(column().apply {
        background = shape(card, 18)
        pad(4, 5)
        Protocol.entries.forEach { type ->
            put(actionRow(type.symbol(), type.title, type.caption, type.color(ui)) { connectionForm(tab, null, type) })
        }
    })
    if (list.isEmpty() && spread) saved.put(panel().apply {
        put(token(Glyph.SERVER), 46, 46)
        put(label(msg(R.string.connect_nas), 18, ink, true), top = 15)
        put(label(msg(R.string.nas_hint), 14, muted), top = 9)
        put(button(msg(R.string.add_smb)) { connectionForm(tab, null, Protocol.SMB) }, top = 12)
    }, top = 16)
    saved.put(section(msg(R.string.system_mounts), msg(R.string.manage)) { showMounts(tab) }, top = 9)
    val mounts = book.mounts()
    if (mounts.isEmpty()) saved.put(label(msg(R.string.mount_empty_hint), 13, muted))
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
internal fun MainActivity.addProtocol(tab: Tab) = actions(msg(R.string.choose_protocol)) {
    Protocol.entries.forEach { type ->
        option(type.symbol(), type.title, type.caption, type.color(ui)) { connectionForm(tab, null, type) }
    }
}

internal fun MainActivity.connectionRow(tab: Tab, p: Profile): View = with(ui) {
    val goto = { openProfile(tab, p) }
    fun more() = actions(p.name) {
        option(Glyph.OPEN, msg(R.string.open_connection), p.server.toString()) { openProfile(tab, p) }
        option(Glyph.TABS, msg(R.string.new_tab_open)) { openProfile(workspace.newTab(), p); render() }
        if (p.isSmb) {
            option(Glyph.SERVER, msg(R.string.list_all_shares)) { go(tab, Place.Share(p.id, "", "")) }
            option(Glyph.FOLDER, msg(R.string.share_by_name)) { manualShare(tab, p) }
        }
        option(Glyph.EDIT, msg(R.string.edit_connection), msg(R.string.edit_password_hint)) { connectionForm(tab, p) }
        if (book.ready(p.id)) option(Glyph.CLOSE, msg(R.string.sign_out), msg(R.string.sign_out_hint)) {
            confirm(msg(R.string.sign_out_question), msg(R.string.sign_out_detail), msg(R.string.sign_out)) { forget(p, false) }
        }
        option(Glyph.TRASH, msg(R.string.remove_connection), msg(R.string.server_files_unchanged), error) {
            confirm(msg(R.string.remove_connection_question), msg(R.string.remove_connection_hint), msg(R.string.remove)) { forget(p, true) }
        }
    }
    row().apply {
        val info = p.protocol.title + "   ·   " + p.server + if (book.ready(p.id)) "" else "   ·   " + msg(R.string.sign_in_needed)
        flex(actionRow(p.protocol.symbol(), p.name, info, p.protocol.color(ui), false, goto).apply {
            setOnLongClickListener { more(); true }
        })
        put(iconButton(Glyph.MORE, msg(R.string.connection_options, p.name)) { more() }, 44, 44)
    }
}

private fun MainActivity.forget(p: Profile, remove: Boolean) {
    if (TransferService.current?.let { it.running && it.request.uses(p.id) } == true) {
        toast(msg(R.string.finish_transfer_first))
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
    prompt(msg(R.string.open_share_title), "", msg(R.string.share_hint)) { value ->
        if (validName(value)) go(tab, Place.Share(p.id, value, ""))
        else toast(msg(R.string.invalid_share))
    }
}

internal fun MainActivity.connectionForm(tab: Tab, previous: Profile?, type: Protocol = previous?.protocol ?: Protocol.SMB,
                                         after: (() -> Unit)? = null) = with(ui) {
    if (previous != null && TransferService.current?.let { it.running && it.request.uses(previous.id) } == true) {
        toast(msg(R.string.finish_transfer_first))
        return@with
    }
    val form = Actions(this@connectionForm, if (previous != null) msg(R.string.connect_to, previous.name) else type.title)
    val inputs = column().apply { pad(9, 3) }
    form.root.put(inputs)
    val smb = type == Protocol.SMB
    inputs.put(label(when {
        smb -> msg(R.string.smb_sign_in_hint)
        type.isPlain -> msg(R.string.plaintext_warning)
        else -> type.caption
    }, 13, if (type.isPlain) orange else muted))
    val host = input(msg(R.string.server_address), previous?.server?.host.orEmpty(),
        msg(R.string.address_hint), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    val port = input(msg(R.string.port), (previous?.server?.port ?: type.port).toString(), type.port.toString(), InputType.TYPE_CLASS_NUMBER)
    val textMode = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    val user = input(msg(R.string.username), previous?.user.orEmpty(), if (smb) msg(R.string.windows_account) else msg(R.string.username), textMode)
    val pass = input(msg(R.string.password), "", msg(R.string.enter_password), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    pass.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    val displayName = input(msg(R.string.connection_name), previous?.name.orEmpty(), msg(R.string.connection_name_hint))
    val domain = input(msg(R.string.domain), previous?.domain.orEmpty(), msg(R.string.optional), textMode)
    val folder = input(msg(R.string.start_path), previous?.root?.replace('\\', '/').orEmpty(),
        if (smb) msg(R.string.optional_share_hint) else msg(R.string.dav_path_hint), textMode)
    fun field(title: String, edit: EditText) = column().apply {
        put(label(title, 13, ink, true))
        put(edit, top = 6)
    }
    inputs.put(row().apply {
        flex(field(msg(R.string.server_address), host))
        put(field(msg(R.string.port), port), 86, left = 9)
    }, top = 16)
    inputs.put(field(msg(R.string.username), user), top = 13)
    inputs.put(field(msg(R.string.password), pass), top = 13)
    val extra = column().apply {
        put(field(msg(R.string.connection_name), displayName))
        if (smb) put(field(msg(R.string.domain), domain), top = 12)
        put(field(if (smb) msg(R.string.share_subfolder) else msg(R.string.start_path), folder), top = 12)
        visibility = if (previous != null || type == Protocol.DAV || type == Protocol.DAVS) View.VISIBLE else View.GONE
    }
    val expand = link(msg(R.string.more_options)) {}
    fun toggle() { expand.text = if (extra.visibility == View.GONE) msg(R.string.more_options) else msg(R.string.less_options) }
    toggle()
    expand.setOnClickListener {
        extra.visibility = if (extra.visibility == View.GONE) View.VISIBLE else View.GONE
        toggle()
    }
    inputs.put(expand, WRAP)
    inputs.put(extra)
    val remember = CheckBox(ctx).apply {
        setTextColor(ink)
        text = msg(R.string.save_password)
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
    val submit = button(msg(R.string.connect_save)) {}
    inputs.put(submit, top = 10)
    val manual = link(msg(R.string.specify_share)) { extra.visibility = View.VISIBLE; toggle(); folder.requestFocus() }
    manual.visibility = View.GONE
    if (smb) inputs.put(manual)
    inputs.gap(6)
    fun fail(message: String) {
        controls.forEach { it.isEnabled = true }
        submit.isEnabled = true
        submit.text = msg(R.string.connect_save)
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
            require(account.isNotBlank()) { msg(R.string.enter_username) }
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
            submit.text = msg(R.string.connecting_wait)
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
                        AlertDialog.Builder(ctx).setTitle(msg(R.string.verify_host))
                            .setMessage(server.toString() + "\n\n" + e.fingerprint + "\n\n" + msg(R.string.verify_host_hint))
                            .setNegativeButton(msg(R.string.cancel), null)
                            .setPositiveButton(msg(R.string.fingerprint_matches)) { _, _ -> connect(e.fingerprint) }.show()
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
    confirm(msg(R.string.mount_documents), detail + "\n\n" + msg(R.string.mount_detail) +
        if (!profile.saved) "\n\n" + msg(R.string.mount_no_password) else "", msg(R.string.mount_read_only)) {
        runCatching { book.mount(profile, place.share, place.path) }
            .onSuccess { toast(msg(R.string.mounted)); render() }
            .onFailure { toast(it.explain()) }
    }
}

private fun MainActivity.unmount(mount: Mount) {
    confirm(msg(R.string.unmount_question, mount.title), msg(R.string.unmount_detail), msg(R.string.unmount)) {
        book.unmount(mount.id)
        render()
    }
}

private fun MainActivity.mountRow(tab: Tab, m: Mount) = with(ui) {
    row().apply {
        background = shape(card, 15)
        flex(actionRow(Glyph.MOUNT, m.title,
            (book.profile(m.profile)?.name ?: "") + if (book.ready(m.profile)) "   ·   " + msg(R.string.readonly) else "   ·   " + msg(R.string.sign_in_needed), violet, false) {
            go(tab, Place.Share(m.profile, m.share, m.path))
        })
        put(iconButton(Glyph.EJECT, msg(R.string.unmount_title, m.title)) { unmount(m) }, 45, 45)
    }
}

internal fun MainActivity.showMounts(tab: Tab) = actions(msg(R.string.system_mounts)) {
    root.put(ui.label(msg(R.string.mount_instructions), 14, ui.muted)
        .apply { pad(10, 9) })
    for (m in book.mounts()) {
        option(Glyph.EJECT, msg(R.string.unmount_title, m.title), book.profile(m.profile)?.name.orEmpty(), ui.violet) { unmount(m) }
    }
    option(Glyph.SERVER, msg(R.string.browse_connections)) { go(tab, Place.NetworkHome) }
}
