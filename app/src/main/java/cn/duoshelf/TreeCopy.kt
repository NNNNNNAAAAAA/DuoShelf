package cn.duoshelf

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
    require(validName(name)) { msg(R.string.invalid_filename) }
    return parent.trimEnd('/') + "/" + name
}
internal fun String.parentPath() = substringBeforeLast('/', "")
internal fun String.leaf() = substringAfterLast('/')

internal data class Picked(val path: String, val item: Item) {
    init { require(item.name == path.leaf() && validName(item.name)) { msg(R.string.no_valid_selection) } }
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
            throw RemoteProblem(msg(R.string.folder_changed))
        val actual = listing.associateBy { it.name }
        for (entry in entries) {
            val now = actual[entry.item.name]
            val item = entry.item
            if (now == null || now.unsafe || item.replacedBy(now) ||
                now.folder != item.folder || !item.folder && (now.size != item.size ||
                    item.modified > 0 && now.modified > 0 && now.modified / 1000 != item.modified / 1000)) {
                throw RemoteProblem(msg(R.string.selection_stale))
            }
            var above = parent
            while (selected.isNotEmpty() && above.isNotEmpty()) {
                require(above.lowercase() !in selected) { msg(R.string.select_parent_only) }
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
    if (stamp() != before) throw RemoteProblem(msg(R.string.reconnect_changed))
    val expected = digest.digest() // Resets the running hash for the fresh stream.
    val check = sha256()
    var offset = 0L
    while (offset < length) {
        control.check()
        val want = minOf(buffer.size.toLong(), length - offset).toInt()
        val n = read(offset, buffer, 0, want)
        if (n !in 1..want) throw RemoteProblem(msg(R.string.reconnect_interrupted))
        check.update(buffer, 0, n)
        digest.update(buffer, 0, n)
        offset += n
    }
    if (!expected.contentEquals(check.digest())) throw RemoteProblem(msg(R.string.replay_mismatch))
}

internal fun Reader.digest(length: Long, control: Control, output: OutputStream? = null,
                           progress: (Int) -> Unit = {}): Proof {
    val before = stamp()
    if (before.size != length) throw RemoteProblem(msg(R.string.length_changed))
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
        if (n !in 1..want) throw RemoteProblem(msg(R.string.transfer_eof))
        output?.write(buffer, 0, n)
        digest.update(buffer, 0, n)
        offset += n
        progress(n)
    }
    control.check()
    if (before != stamp()) throw RemoteProblem(msg(R.string.transfer_changed))
    return Proof(before, digest.digest().hex())
}

internal fun Reader.confirmOriginal(expected: Proof, control: Control) {
    if (stamp() != expected.stamp || digest(expected.stamp.size, control) != expected)
        throw RemoteProblem(msg(R.string.source_kept))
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
    private val rootInfo get() = roots.singleOrNull()?.destination?.leaf() ?: msg(R.string.item_count, roots.size)

    private fun scan(pick: Picked, root: Int, suffix: String, depth: Int) {
        control.check()
        val item = pick.item
        require(!item.unsafe) { msg(R.string.transfer_special) }
        LocalFiles.name(item.name)
        require(!LocalFiles.temporary.matches(item.name) && !item.name.startsWith(".duoshelf-stage-")) {
            msg(R.string.move_pending)
        }
        pathBytes += pick.path.length + suffix.length
        require(depth <= 64 && nodes.size < 50_000 && pathBytes < 8_000_000) { msg(R.string.selection_too_large) }
        nodes += Node(pick, root, suffix)
        if (!item.folder) {
            require(item.size in 0..MAX_PARTS.toLong() * PART) { msg(R.string.unknown_or_large) }
            total += item.size
            return
        }
        val names = HashSet<String>()
        for (child in source.children(pick.path)) {
            require(names.add(child.name.lowercase())) { msg(R.string.case_conflict) }
            scan(Picked(joinPath(pick.path, child.name), child), root, joinPath(suffix, child.name), depth + 1)
        }
    }

    private fun prepare(items: List<Picked>, folder: String, move: Boolean, direct: Boolean) {
        require(items.isNotEmpty() && items.size <= 50_000) { msg(R.string.transfer_batches) }
        val same = source.scope == target.scope
        val selected = items.map { it.path.lowercase() }.toSet()
        require(selected.size == items.size) { msg(R.string.duplicate_selection) }
        val existing = target.children(folder).mapTo(HashSet()) { it.name.lowercase() }
        source.validatePicks(items, selected, control)
        if (same) for (entry in items) {
            require(!move || !entry.path.parentPath().equals(folder, true)) { msg(R.string.already_here) }
            require(!entry.item.folder || !(folder + "/").startsWith(entry.path + "/", true)) {
                msg(R.string.paste_into_itself)
            }
        }
        for ((i, pick) in items.withIndex()) {
            val item = pick.item
            val split = if (item.folder) item.name.length else item.name.lastIndexOf('.').takeIf { it > 0 } ?: item.name.length
            var name = item.name
            var count = 0
            while (!existing.add(name.lowercase())) {
                require(++count <= 10_000) { msg(R.string.too_many_conflicts) }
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
        meter.begin(Progress(Phase.VERIFYING, item.size, plan = plan, info = msg(R.string.read_back, name)))
        val saved = target.reader(temp).use { it.digest(item.size, control, progress = meter::add) }
        if (saved.sha != proof.sha) throw RemoteProblem(msg(R.string.verify_target_failed))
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
                meter.begin(Progress(Phase.VERIFYING, item.size, plan = plan, info = msg(R.string.verify_before_move, item.name)))
                val final = target.reader(dst).use { it.digest(item.size, control, progress = meter::add) }
                if (final.sha != node.proof?.sha) throw RemoteProblem(msg(R.string.destination_changed))
            }
        }
        for (node in nodes.asReversed()) {
            control.check()
            val item = node.pick.item
            meter.begin(Progress(Phase.REMOVING, total, total, plan = plan, info = msg(R.string.removing_checked, item.name)))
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
        meter.begin(Progress(Phase.SCANNING, plan = plan, info = msg(R.string.checking_paths)))
        try {
            control.check()
            val direct = move && items.size == 1 && source === target && source is SmbTree
            prepare(items, folder, move, direct)
            if (direct) {
                val item = items.single()
                val dst = roots.single()
                control.check()
                meter.begin(Progress(Phase.PUBLISHING, plan = plan, info = msg(R.string.moving_on_server)))
                source.rename(item.path, dst.destination, item.item.folder)
                published++
                val bytes = if (item.item.folder) 0L else item.item.size
                meter.begin(Progress(Phase.COMPLETE, bytes, bytes, plan = plan, filename = dst.destination.leaf(),
                    info = msg(R.string.moved_directly)))
                return
            }
            val started = System.nanoTime()
            for ((i, node) in nodes.withIndex()) {
                control.check()
                copy(node, i)
            }
            control.check()
            meter.begin(Progress(Phase.PUBLISHING, total, total, plan = plan, info = msg(R.string.verified_saving)))
            for (root in roots) {
                control.check()
                target.rename(root.temp, root.destination, root.folder)
                published++
            }
            val kept = if (move) removeOriginals() else 0
            val elapsed = (System.nanoTime() - started).coerceAtLeast(1) / 1e9
            val message = when {
                kept > 0 -> msg(R.string.unconfirmed_removals, kept)
                move -> msg(R.string.verified_move)
                else -> msg(R.string.verified_copy)
            }
            meter.begin(Progress(if (kept == 0) Phase.COMPLETE else Phase.RETAINED, total, total,
                average = total / elapsed / 1e6, duration = elapsed, plan = plan, filename = rootInfo,
                info = message, detailCount = kept, hash = nodes.singleOrNull()?.proof?.sha.orEmpty()))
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
            val result = if (cancelled) msg(R.string.job_cancelled) else e.explain()
            val note = if (published == 0) msg(R.string.originals_kept) else msg(R.string.saved_check_folders, published)
            meter.begin(Progress(if (cancelled) Phase.CANCELLED else Phase.FAILED, total, transferred,
                plan = plan, info = result + "\n" + note + if (left > 0) "\n" + msg(R.string.temporary_left, left) else ""))
        }
    }
}
