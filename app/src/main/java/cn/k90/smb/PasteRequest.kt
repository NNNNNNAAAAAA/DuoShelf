package cn.k90.smb

import java.io.Closeable

internal sealed interface TransferRequest : Closeable {
    val plan: Plan
    val benchmark: Boolean
    val name: String
    val folder: String
    val route: String
    val move: Boolean get() = false
    fun uses(id: String): Boolean
}

/** A snapshot prevents a clipboard from following a later edit to an account or host. */
internal data class Storage(val profile: Profile? = null, val share: String = "") {
    val local get() = profile == null
    val label get() = if (profile == null) "本机" else profile.name + if (profile.isSmb) " / " + share else ""
    val protocol get() = profile?.protocol?.title ?: "本机"
    init { require(if (profile == null) share.isEmpty() else validName(share)) { "请进入具体的共享目录" } }
    fun display(folder: String): String = if (local) folder.ifEmpty { "本机下载目录" }
        else label + folder.ifEmpty { "/" }

    fun login(book: Connections): Login? {
        val p = profile ?: return null
        if (p != book.profile(p.id)) throw RemoteProblem("连接设置已变化，请重新选择")
        val login = book.login(p.id)
        if (login.server != p.server || login.user != p.user || login.domain != p.domain || login.pin != p.pin) {
            login.close()
            throw RemoteProblem("账户信息已变化，请重新选择")
        }
        return login
    }

    fun tree(fs: LocalFiles, login: Login?): TransferTree =
        if (local) DiskTree(fs) else remoteTree(requireNotNull(login), share)
}

internal data class FileClip(val source: Storage, val items: List<Picked>, val move: Boolean) {
    init { require(items.isNotEmpty()) }
    val name get() = if (items.size == 1) items.first().item.name else items.size.toString() + " 个项目"
    fun directMove(to: Storage) = move && items.size == 1 && source.profile?.isSmb == true && source == to
    val verb get() = if (move) "移动" else "复制"
    val origin get() = items.map { it.path.parentPath() }.distinct().singleOrNull()?.let { source.display(it) } ?: source.label
}

internal interface BatchRequest : TransferRequest {
    val clip: FileClip
    val destination: Storage
    val operation get() = clip.verb
    val target get() = destination.display(folder)
    override val plan get() = Plan(1)
    override val benchmark get() = false
    override val name get() = clip.name
    override val move get() = clip.move
    override val route get() = clip.source.protocol + " → " + destination.protocol
    override fun uses(id: String) = clip.source.profile?.id == id || destination.profile?.id == id
    fun run(control: Control, meter: Meter)
}

internal class PasteRequest(
    override val clip: FileClip,
    override val destination: Storage,
    override val folder: String,
    private val files: LocalFiles,
    private val input: Login?,
    private val output: Login?
) : BatchRequest {
    override fun run(control: Control, meter: Meter) {
        if (clip.source.local) clip.items.forEach {
            control.check()
            if (it.item.fileId != 0L) it.item.checkLocal(java.io.File(it.path))
        }
        clip.source.tree(files, input).use { from ->
            if (clip.directMove(destination)) {
                TreeCopy(from, from, control, meter).run(clip.items, folder, true)
                return
            }
            destination.tree(files, output).use { to ->
                TreeCopy(from, to, control, meter).run(clip.items, folder, move)
            }
        }
    }

    override fun close() {
        input?.close()
        output?.close()
    }
}
