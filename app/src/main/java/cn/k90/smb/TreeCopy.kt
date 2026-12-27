package cn.k90.smb

import java.io.Closeable
import java.io.OutputStream
import java.util.UUID

/** A storage volume or one authenticated share. Paths never contain a user or a password. */
internal interface TransferTree : Closeable {
    val scope: String
    fun children(folder: String): List<Item>
    fun reader(path: String): Reader
    fun mkdir(path: String)
    fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit)
    fun rename(path: String, to: String, directory: Boolean)
    /** For files, [expected] is supplied only when removing an original, never for a partial copy. */
    fun remove(path: String, directory: Boolean, expected: Proof?, control: Control)
    override fun close() = Unit
}

internal fun joinPath(parent: String, name: String): String {
    require(validName(name)) { "文件名无效" }
    return parent.trimEnd('/') + "/" + name
}
internal fun String.parentPath() = substringBeforeLast('/', "")
internal fun String.leaf() = substringAfterLast('/')

internal data class Picked(val path: String, val item: Item) {
    init { require(item.name == path.leaf() && validName(item.name)) { "未选中有效项目" } }
}

/** In a complete snapshot every descendant is expected, including empty directories.
 * Siblings outside the selection may change independently. */
internal fun TransferTree.validatePicks(items: List<Picked>, selected: Set<String>, control: Control,
                                        completeSnapshot: Boolean = false) {
    val byParent = items.groupBy { it.path.parentPath() }
    val complete = if (completeSnapshot) items.filter { it.item.folder }.mapTo(HashSet()) { it.path } else emptySet()
    for (parent in byParent.keys + complete) {
        control.check()
        val entries = byParent[parent].orEmpty()
        val listing = children(parent)
        if (parent in complete && listing.size != entries.size)
            throw RemoteProblem("文件夹内容已变化，请刷新后重新选择")
        val actual = listing.associateBy { it.name }
        for (entry in entries) {
            val now = actual[entry.item.name]
            val item = entry.item
            if (now == null || now.unsafe || item.replacedBy(now) ||
                now.folder != item.folder || !item.folder && (now.size != item.size ||
                    item.modified > 0 && now.modified > 0 && now.modified / 1000 != item.modified / 1000)) {
                throw RemoteProblem("所选项目已变化，请刷新后重新选择")
            }
            var above = parent
            while (selected.isNotEmpty() && above.isNotEmpty()) {
                require(above.lowercase() !in selected) { "所选项目包含父目录，请只选父目录" }
                above = above.parentPath()
            }
        }
    }
}

internal data class Proof(val stamp: Stamp, val sha: String)

/** Recover one early FTP data-channel EOF without trusting REST or appending
 * bytes from a different version. Only replay a bounded prefix. No extra
 * output or progress is emitted while comparing it with the original read. */
private fun Reader.replayPrefix(before: Stamp, length: Long, buffer: ByteArray,
                                digest: java.security.MessageDigest, control: Control) {
    control.check()
    if (stamp() != before) throw RemoteProblem("重新连接时源文件已变化，原件保留")
    val expected = digest.digest() // Resets the running hash for the fresh stream.
    val check = sha256()
    var offset = 0L
    while (offset < length) {
        control.check()
        val want = minOf(buffer.size.toLong(), length - offset).toInt()
        val n = read(offset, buffer, 0, want)
        if (n !in 1..want) throw RemoteProblem("重新连接后读取仍然中断，原件保留")
        check.update(buffer, 0, n)
        digest.update(buffer, 0, n)
        offset += n
    }
    if (!expected.contentEquals(check.digest())) throw RemoteProblem("重读内容不一致，原件保留")
}

internal fun Reader.digest(length: Long, control: Control, output: OutputStream? = null,
                           progress: (Int) -> Unit = {}): Proof {
    val before = stamp()
    if (before.size != length) throw RemoteProblem("文件长度已变化，原件保留")
    val buffer = ByteArray(minOf(maxRead, 512 * KIB).coerceAtLeast(1))
    val digest = sha256()
    var replayed = false
    var offset = 0L
    while (offset < length) {
        control.check()
        val want = minOf(buffer.size.toLong(), length - offset).toInt()
        val n = read(offset, buffer, 0, want)
        if (n == -1 && !replayed && offset <= 8L * MIB && this is StreamReader && replayEarlyEof) {
            replayed = true
            replayPrefix(before, offset, buffer, digest, control)
            continue
        }
        if (n !in 1..want) throw RemoteProblem("读取中断或文件提前结束，原件保留")
        output?.write(buffer, 0, n)
        digest.update(buffer, 0, n)
        offset += n
        progress(n)
    }
    control.check()
    if (before != stamp()) throw RemoteProblem("传输时文件发生变化，原件保留")
    return Proof(before, digest.digest().hex())
}

internal fun Reader.confirmOriginal(expected: Proof, control: Control) {
    if (stamp() != expected.stamp || digest(expected.stamp.size, control) != expected)
        throw RemoteProblem("源文件有变化，已保留")
    control.check()
}

/** One bounded inventory, one streaming file at a time. Nothing is removed during the copy phase. */
internal class TreeCopy(
    private val source: TransferTree,
    private val target: TransferTree,
    private val control: Control,
    private val meter: Meter
) {
    private data class Node(val pick: Picked, val root: Int, val suffix: String, var proof: Proof? = null)
    private data class Root(val temp: String, val destination: String, val folder: Boolean)
    private val nodes = ArrayList<Node>()
    private val roots = ArrayList<Root>()
    private var total = 0L
    private var transferred = 0L
    private var published = 0
    private val plan = Plan(1)
    private var pathBytes = 0L
    internal var failure: Exception? = null
        private set
    private val created = ArrayList<Node>()
    private val rootInfo get() = roots.singleOrNull()?.destination?.leaf() ?: (roots.size.toString() + " 个项目")

    private fun scan(pick: Picked, root: Int, suffix: String, depth: Int) {
        control.check()
        val item = pick.item
        require(!item.unsafe) { "不能传输符号链接、重解析点或特殊文件" }
        LocalFiles.name(item.name)
        require(!LocalFiles.temporary.matches(item.name) && !item.name.startsWith(".duoshelf-stage-")) {
            "不能移动未完成的传输文件"
        }
        pathBytes += pick.path.length + suffix.length
        require(depth <= 64 && nodes.size < 50_000 && pathBytes < 8_000_000) { "目录过深或项目过多，请分批选择" }
        nodes += Node(pick, root, suffix)
        if (!item.folder) {
            require(item.size in 0..MAX_PARTS.toLong() * PART) { "无法确定文件长度，或单个文件超过 1 TiB" }
            total += item.size
            return
        }
        val names = HashSet<String>()
        for (child in source.children(pick.path)) {
            require(names.add(child.name.lowercase())) { "源目录包含仅大小写不同的同名项目，请分开复制" }
            scan(Picked(joinPath(pick.path, child.name), child), root, joinPath(suffix, child.name), depth + 1)
        }
    }

    private fun prepare(items: List<Picked>, folder: String, move: Boolean, direct: Boolean) {
        require(items.isNotEmpty() && items.size <= 50_000) { "请分批选择要传输的项目" }
        val same = source.scope == target.scope
        val selected = items.map { it.path.lowercase() }.toSet()
        require(selected.size == items.size) { "不能重复选择同一项目" }
        val existing = target.children(folder).mapTo(HashSet()) { it.name.lowercase() }
        source.validatePicks(items, selected, control)
        if (same) for (entry in items) {
            require(!move || !entry.path.parentPath().equals(folder, true)) { "所选项目已在此目录" }
            require(!entry.item.folder || !(folder + "/").startsWith(entry.path + "/", true)) {
                "不能将文件夹粘贴到自身或子目录"
            }
        }
        for ((i, pick) in items.withIndex()) {
            val item = pick.item
            val split = if (item.folder) item.name.length else item.name.lastIndexOf('.').takeIf { it > 0 } ?: item.name.length
            var name = item.name
            var count = 0
            while (!existing.add(name.lowercase())) {
                require(++count <= 10_000) { "同名项目过多" }
                name = item.name.take(split) + " (" + count + ")" + item.name.drop(split)
            }
            val temp = joinPath(folder, ".duoshelf-stage-" + UUID.randomUUID())
            roots += Root(temp, joinPath(folder, LocalFiles.name(name)), item.folder)
            if (!direct) scan(pick, i, "", 0)
        }
    }

    private fun copy(node: Node, index: Int) {
        val temp = roots[node.root].temp + node.suffix
        val item = node.pick.item
        if (item.folder) {
            target.mkdir(temp)
            created += node
            return
        }
        val name = (index + 1).toString() + " / " + nodes.size + "   ·   " + item.name
        meter.begin(Progress(Phase.COPYING, total, transferred, plan = plan, info = name))
        source.reader(node.pick.path).use { input ->
            target.write(temp, item.size, { created += node }) { out ->
                node.proof = input.digest(item.size, control, out, meter::add)
            }
        }
        val proof = requireNotNull(node.proof)
        control.check()
        meter.begin(Progress(Phase.VERIFYING, item.size, plan = plan, info = "回读目标   ·   $name"))
        val saved = target.reader(temp).use { it.digest(item.size, control, progress = meter::add) }
        if (saved.sha != proof.sha) throw RemoteProblem("目标校验失败，源文件保留")
        transferred += item.size
    }

    private fun removeOriginals(): Int {
        var kept = 0
        // Check the final names again before changing any source. Never issue a recursive remove.
        for (node in nodes) {
            control.check()
            val dst = roots[node.root].destination + node.suffix
            val item = node.pick.item
            if (item.folder) {
                target.children(dst)
            } else {
                meter.begin(Progress(Phase.VERIFYING, item.size, plan = plan, info = "移动前确认目标   ·   " + item.name))
                val final = target.reader(dst).use { it.digest(item.size, control, progress = meter::add) }
                if (final.sha != node.proof?.sha) throw RemoteProblem("目标文件已变化，源文件保留")
            }
        }
        for (node in nodes.asReversed()) {
            control.check()
            val item = node.pick.item
            meter.begin(Progress(Phase.REMOVING, total, total, plan = plan, info = "核对并移走原件   ·   " + item.name))
            try {
                if (item.folder && source.children(node.pick.path).isNotEmpty()) {
                    kept++
                } else {
                    source.remove(node.pick.path, item.folder, node.proof, control)
                }
            } catch (e: Exception) {
                control.check()
                kept++
            }
        }
        return kept
    }

    fun run(items: List<Picked>, folder: String, move: Boolean) {
        meter.begin(Progress(Phase.SCANNING, plan = plan, info = "检查路径、文件大小和同名项目"))
        try {
            control.check()
            val direct = move && items.size == 1 && source === target && source is SmbTree
            prepare(items, folder, move, direct)
            if (direct) {
                val item = items.single()
                val dst = roots.single()
                control.check()
                meter.begin(Progress(Phase.PUBLISHING, plan = plan, info = "在共享内移动"))
                source.rename(item.path, dst.destination, item.item.folder)
                published++
                val bytes = if (item.item.folder) 0L else item.item.size
                meter.begin(Progress(Phase.COMPLETE, bytes, bytes, plan = plan, filename = dst.destination.leaf(),
                    info = "已在同一 SMB 共享内直接移动"))
                return
            }
            val started = System.nanoTime()
            for ((i, node) in nodes.withIndex()) {
                control.check()
                copy(node, i)
            }
            control.check()
            meter.begin(Progress(Phase.PUBLISHING, total, total, plan = plan, info = "校验通过，正在保存"))
            for (root in roots) {
                control.check()
                target.rename(root.temp, root.destination, root.folder)
                published++
            }
            val kept = if (move) removeOriginals() else 0
            val elapsed = (System.nanoTime() - started).coerceAtLeast(1) / 1e9
            val message = when {
                kept > 0 -> "目标已复制，$kept 个原项目未能确认移除，请核对权限和内容"
                move -> "移动完成，已核验全部目标文件"
                else -> "复制完成，已核验全部目标文件"
            }
            meter.begin(Progress(if (kept == 0) Phase.COMPLETE else Phase.RETAINED, total, total,
                average = total / elapsed / 1e6, duration = elapsed, plan = plan, filename = rootInfo,
                info = message, hash = nodes.singleOrNull()?.proof?.sha.orEmpty()))
        } catch (e: Exception) {
            failure = e
            var left = 0
            for (node in created.asReversed()) {
                if (node.root < published) continue
                val path = roots[node.root].temp + node.suffix
                try { target.remove(path, node.pick.item.folder, null, Control()) }
                catch (_: Exception) { left++ }
            }
            val cancelled = control.reason != null
            val result = if (cancelled) "任务已取消" else e.explain()
            val note = if (published == 0) "未移除原件" else "已保存 $published 项，请核对源目录和目标目录"
            meter.begin(Progress(if (cancelled) Phase.CANCELLED else Phase.FAILED, total, transferred,
                plan = plan, info = result + "。 " + note + if (left > 0) "，有 $left 个临时项目未清理" else ""))
        }
    }
}
