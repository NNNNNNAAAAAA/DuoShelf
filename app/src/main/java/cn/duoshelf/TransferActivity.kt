package cn.duoshelf

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class Selection(val profile: String, val remote: Remote, val size: Long, var plan: Plan,
    var expected: String = "", val folder: String = "", var tested: Progress? = null)

fun Record.localFolder(): String {
    val parsed = Uri.parse(uri)
    return if (parsed.scheme == "file") File(requireNotNull(parsed.path)).parent.orEmpty() else ""
}

internal class History(context: Context) {
    private val prefs = context.getSharedPreferences("history", Context.MODE_PRIVATE)
    fun entries(): List<JSONObject> = runCatching {
        val history = JSONArray(prefs.getString("log", "[]"))
        List(history.length()) { history.getJSONObject(it) }
    }.getOrDefault(emptyList())

    fun add(job: TransferJob) {
        val result = job.view()
        val paste = job.request as? BatchRequest
        val entry = JSONObject().put("name", result.filename).put("size", result.total).put("rate", result.average)
            .put("hash", result.hash).put("time", System.currentTimeMillis()).put("folder", job.request.folder)
            .put("operation", when {
                result.phase == Phase.RETAINED -> "review"
                paste is ArchiveRequest -> if (paste.extract) "extract" else "compress"
                paste?.move == true -> "move"
                else -> "copy"
            })
        if (paste == null) {
            entry.put("protocol", (job.request as Request).remote.server.protocol.title + " → LOCAL")
                .put("workers", result.plan.workers).put("request", result.plan.request)
        } else {
            fun Storage.endpoint() = profile?.protocol?.title ?: "LOCAL"
            val origin = if (paste is IncomingRequest) "SHARED" else paste.clip.source.endpoint()
            entry.put("protocol", origin + " → " + paste.destination.endpoint())
                .put("plan", when {
                    paste is ArchiveRequest -> paste.format.label
                    paste.clip.directMove(paste.destination) -> "direct"
                    else -> "verify"
                })
                .put("destination", paste.target).put("profile", paste.destination.profile?.id.orEmpty())
                .put("share", paste.destination.share).put("detailCount", result.detailCount)
            if (paste !is ArchiveRequest) entry.put("items", paste.clip.items.size)
        }
        append(entry)
    }

    fun addLocal(clip: FileClip, saved: List<File>, folder: File, bytes: Long, elapsed: Double) {
        val size = if (clip.move) clip.items.sumOf { if (it.item.folder) 0 else it.item.size } else bytes
        val rate = if (clip.move) 0.0 else size / elapsed / 1e6
        append(JSONObject().put("name", saved.singleOrNull()?.name ?: clip.name)
            .put("operation", if (clip.move) "move" else "copy").put("protocol", "LOCAL → LOCAL")
            .put("items", saved.size)
            .put("size", size).put("rate", rate).put("time", System.currentTimeMillis())
            .put("folder", folder.path).put("plan", if (clip.move) "local_move" else "local_copy"))
    }
    private fun append(entry: JSONObject) = synchronized(lock) {
        val array = JSONArray().put(entry)
        entries().take(29).forEach { array.put(it) }
        prefs.edit().putString("log", array.toString()).apply()
    }
    private companion object { val lock = Any() }
    fun clear() = synchronized(lock) { prefs.edit().remove("log").apply() }
    fun plan(p: Profile): Plan {
        if (!p.isSmb) return Plan(1)
        return Plan(prefs.getInt("workers." + p.id, 8), prefs.getInt("block." + p.id, 512 * KIB))
    }
    fun remember(id: String, plan: Plan) {
        prefs.edit().putInt("workers.$id", plan.workers).putInt("block.$id", plan.request).apply()
    }
}

class TransferActivity : Screen() {
    internal val split get() = resources.configuration.screenWidthDp >= 800
    internal var selection: Selection? = null
    internal var pending: Record? = null
    private var screen: ProgressView? = null
    private var loaded = false
    private var busy = false
    private var seen: TransferJob? = null

    companion object {
        internal fun launch(ctx: Context, target: Selection? = null) {
            ctx.startActivity(intent(ctx, target))
        }
        internal fun intent(ctx: Context, target: Selection?) =
            Intent(ctx, TransferActivity::class.java).apply {
                if (target != null && TransferService.current?.running != true) {
                    TransferService.dismiss()
                    putExtra("profile", target.profile)
                    putExtra("share", target.remote.share)
                    putExtra("path", target.remote.path)
                    putExtra("size", target.size)
                    putExtra("folder", target.folder)
                    putExtra("workers", target.plan.workers)
                    putExtra("block", target.plan.request)
                    putExtra("hash", target.expected)
                }
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selection = lastNonConfigurationInstance as? Selection
        if (selection == null) {
            val id = intent.getStringExtra("profile")
            val p = id?.let { book.profile(it) }
            val job = TransferService.current
            if (job?.request is Request) {
                val r = job.request
                selection = Selection(r.profileId, r.remote, r.size, r.plan, r.expected, r.folder)
            } else if (p != null) {
                selection = Selection(p.id, Remote(p.server, intent.getStringExtra("share")!!,
                    intent.getStringExtra("path")!!), intent.getLongExtra("size", 0),
                    Plan(intent.getIntExtra("workers", 8), intent.getIntExtra("block", 512 * KIB)),
                    intent.getStringExtra("hash").orEmpty(), intent.getStringExtra("folder").orEmpty())
            }
        }
        if (selection == null && TransferService.current?.request !is BatchRequest) finish()
    }
    override fun onRetainNonConfigurationInstance(): Any? = selection
    override fun onStart() {
        super.onStart()
        if (!isFinishing) render()
    }
    override fun onStop() {
        handler.removeCallbacks(poll)
        super.onStop()
    }

    override fun back() {
        val job = TransferService.current
        if (job != null && !job.running && job.request is Request && job.view().phase != Phase.COMPLETE) {
            TransferService.dismiss()
            render()
        } else {
            if (job != null && !job.running) TransferService.dismiss()
            finish()
        }
    }

    internal fun confirmDiscard() {
        val record = pending ?: return
        confirm(msg(R.string.discard_question), msg(R.string.discard_chunks), msg(R.string.discard)) {
            if (TransferService.current?.running == true) return@confirm
            async({ store.discard(record) }) {
                it.onSuccess { TransferService.dismiss(); finish() }.onFailure { toast(it.explain()) }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 91) {
            if (canManage()) selection?.let { start(it, false) }
            else toast(msg(R.string.android_storage_required))
        }
    }

    internal fun start(selection: Selection, probe: Boolean) {
        if (busy || TransferService.current?.running == true) return
        val expected = selection.expected.trim().lowercase()
        if (!probe && expected.isNotEmpty() && !expected.matches(Regex("[0-9a-f]{64}"))) {
            toast(msg(R.string.hash_format))
            return
        }
        if (selection.size < 0L) { toast(msg(R.string.no_remote_size)); return }
        if (!probe && Build.VERSION.SDK_INT < 29 && !canManage()) {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 91)
            return
        }
        hideKeyboard()
        busy = true
        async({ book.login(selection.profile) }) { result ->
            busy = false
            val login = result.getOrElse { toast(it.explain()); return@async }
            try {
                check(login.server == selection.remote.server && active)
                val folder = if (Build.VERSION.SDK_INT < 29 && !probe && selection.folder.isEmpty())
                    File(volumes().first().root, android.os.Environment.DIRECTORY_DOWNLOADS).path else selection.folder
                val request = Request(login, selection.remote, selection.size, selection.plan, expected, probe,
                    selection.profile, folder)
                TransferService.start(this, request)
                if (!probe) History(this).remember(selection.profile, selection.plan)
            } catch (_: Exception) {
                login.close()
                toast(msg(R.string.foreground_failed))
                return@async
            }
            render()
            if (!probe) askForNotices()
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!active) return
            val job = TransferService.current
            if (job == null || !job.running) {
                render()
                return
            }
            screen?.update(job.view())
            handler.postDelayed(this, 350)
        }
    }

    internal fun render() {
        if (!active || isFinishing) return
        handler.removeCallbacks(poll)
        val job = TransferService.current
        if (job?.running == true) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        screen = null
        if (job?.running == true) {
            val view = ProgressView(this, job)
            screen = view
            display(view.root, compact = !split)
            handler.post(poll)
            return
        }
        if (job?.request is BatchRequest) {
            display(resultPage(job), compact = !split)
            return
        }
        if (!loaded || job != null && seen !== job) {
            if (busy) return
            busy = true
            seen = job
            if (job != null && job.view().phase == Phase.TUNED) {
                selection?.let {
                    it.tested = job.view()
                    it.plan = job.view().plan
                    History(this).remember(it.profile, it.plan)
                }
            }
            display(ui.label(msg(R.string.loading_task), 15, ui.muted).apply { gravity = Gravity.CENTER })
            async(store::load) { result ->
                busy = false
                loaded = true
                pending = result.getOrElse { toast(it.explain()); finish(); return@async }
                render()
            }
            return
        }
        if (job != null) display(resultPage(job), compact = !split)
        else selection?.let { display(selectionPage(it), compact = !split) } ?: finish()
    }
}
