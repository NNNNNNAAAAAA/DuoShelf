package cn.duoshelf

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import java.io.File
import java.io.OutputStream

private fun List<IncomingFile>.picks() = mapIndexed { i, file -> Picked("/$i/" + file.item.name, file.item) }

/** A distinct virtual parent per grant lets two providers send the same file name. */
private class IncomingTree(
    private val app: Context, private val files: List<IncomingFile>,
    private val signal: CancellationSignal, private val control: Control
) : TransferTree {
    override val scope = "incoming"
    private val cached = mutableMapOf<Int, File>()
    private var singleStream: java.io.InputStream? = null
    private var measured: Long? = null

    fun prepare(meter: Meter): List<Picked> = files.picks().mapIndexed { i, entry ->
        control.check()
        if (entry.item.size >= 0) return@mapIndexed entry
        files[i].preview.size()?.let { return@mapIndexed entry.copy(item = entry.item.copy(size = it)) }
        meter.begin(Progress(Phase.SCANNING, plan = Plan(1), info = entry.item.name))
        // An ordinary file descriptor may know the exact length even if the provider's cursor did not.
        // Hold at most one handle across the inventory step. Large batches must not exhaust the FD limit.
        val input = files[i].open(app, signal) { size ->
            if (size > MAX_PARTS.toLong() * PART) throw LocalFailure(msg(R.string.unknown_or_large))
            if (files.size == 1 && size >= 0) measured = size
        }
        measured?.let { size ->
            singleStream = input
            return@mapIndexed entry.copy(item = entry.item.copy(size = size))
        }
        // Unknown pipes and batch items are copied into random, private cache files.
        val temp = input.use { stream ->
            cacheIncoming(stream, app.cacheDir, control, minOf(MAX_PARTS.toLong() * PART, ArchiveNames.space(app.cacheDir)))
                .also { cached[i] = it }
        }
        entry.copy(item = entry.item.copy(size = temp.length()))
    }

    private fun index(folder: String) = folder.removePrefix("/").toInt().also { require(it in files.indices) }
    override fun children(folder: String): List<Item> {
        val i = index(folder)
        val item = files[i].item
        val length = measured ?: cached[i]?.length() ?: files[i].preview.size()
        return listOf(if (length != null) item.copy(size = length) else item)
    }

    override fun reader(path: String): Reader {
        control.check()
        val i = index(path.parentPath())
        val entry = files[i]
        require(entry.item.name == path.leaf())
        singleStream?.let { input ->
            singleStream = null
            return IncomingStream(input, checkNotNull(measured))
        }
        val file = cached[i]
        return if (file != null) IncomingStream(file.inputStream(), file.length())
            else IncomingStream(entry.open(app, signal), entry.preview.size() ?: entry.item.size)
    }

    override fun close() {
        runCatching { singleStream?.close() }
        cached.values.forEach { it.delete() }
    }
    private fun readOnly(): Nothing = throw UnsupportedOperationException()
    override fun mkdir(path: String) = readOnly()
    override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) = readOnly()
    override fun rename(path: String, to: String, directory: Boolean) = readOnly()
    override fun remove(path: String, directory: Boolean, expected: Proof?, control: Control) = readOnly()
}

/** Like a paste, but the original can only be read once and can never be moved or deleted. */
internal class IncomingRequest(
    private val app: Context, files: List<IncomingFile>,
    override val destination: Storage, override val folder: String
) : BatchRequest {
    private var sources = files
    private val signal = CancellationSignal()
    override val clip = FileClip(Storage(), files.picks(), false)
    override val origin get() = msg(R.string.incoming_source)
    override val route get() = origin + " → " + destination.protocol

    fun grantTo(service: Intent) {
        val uris = sources.mapNotNull { if (it.preview.complete) null else it.uri }
        if (uris.isEmpty()) return
        val data = ClipData.newRawUri("DuoShelf", uris.first())
        uris.drop(1).forEach { data.addItem(ClipData.Item(it)) }
        service.clipData = data
        service.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun cancel() { signal.cancelProvider() }

    override fun run(control: Control, meter: Meter) {
        val fs = LocalFiles(app.volumes())
        val useDownloads = destination.local && folder.isEmpty()
        if (destination.local && !useDownloads) {
            if (!app.canManage()) throw LocalFailure(msg(R.string.folder_needs_permission))
            val parent = fs.checked(File(folder))
            if (parent == File(fs.volumes.first().root, Environment.DIRECTORY_DOWNLOADS) &&
                !parent.exists() && !parent.mkdir()) throw LocalFailure(msg(R.string.create_download_folder))
        }
        IncomingTree(app, sources, signal, control).use { from ->
            val items = from.prepare(meter)
            control.check()
            destination.login(Connections(app)).use { login ->
                val target = if (Build.VERSION.SDK_INT >= 29 && useDownloads) IncomingDownloads(app)
                    else destination.tree(fs, login)
                target.use { to ->
                    TreeCopy(from, to, control, meter).run(items, folder, false)
                    if (Build.VERSION.SDK_INT >= 29 && to is IncomingDownloads && items.size == 1) {
                        val result = meter.view()
                        if (result.phase == Phase.COMPLETE) to.savedName?.let { meter.begin(result.copy(filename = it)) }
                    }
                }
            }
        }
    }

    // Only the display names and transfer result may outlive this job. Drop all inbound grants and text.
    override fun close() {
        sources.forEach { it.preview.close() }
        sources = emptyList()
    }
}
