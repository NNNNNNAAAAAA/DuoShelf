package cn.duoshelf

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.text.TextUtils
import android.view.View
import java.io.File

/**
 * This is the only exported file receiver. Its caller never gets a path or a handle in return.
 * VIEW keeps this Activity below the reader to maintain the temporary grant until the reader exits.
 */
@Suppress("DEPRECATION")
class IncomingActivity : Screen() {
    private companion object {
        const val PREVIEW = 21
        const val FOLDER = 22
    }
    private val signal = CancellationSignal()
    private var sources = emptyList<IncomingFile>()
    private var previewPending = false
    private var resumed = false
    private var expanded = false
    private var busy = false
    private var target = Storage()
    private var folder = ""
    private val downloads get() = File(volumes().first().root, Environment.DIRECTORY_DOWNLOADS)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previewPending = intent.action == Intent.ACTION_VIEW && savedInstanceState?.getBoolean("previewed") != true
        expanded = savedInstanceState?.getBoolean("expanded") == true
        // Never restore parameters from the caller's extras. After process death ask for a new destination.
        showMessage(msg(R.string.reading), false)
        val app = applicationContext
        val request = intent
        async({ app.incomingFiles(request, signal) }) { result ->
            result.onSuccess {
                sources = it
                render()
                previewIfNeeded()
            }.onFailure {
                showMessage(msg(if (it is IllegalArgumentException) R.string.incoming_invalid else R.string.incoming_access), true)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        previewIfNeeded()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("previewed", !previewPending)
        outState.putBoolean("expanded", expanded)
    }

    override fun onDestroy() {
        signal.cancelProvider()
        // Once started, the service owns the previews until the worker has finished with them.
        if (!busy && sources.isNotEmpty()) {
            val owned = sources
            background.execute { owned.forEach { it.preview.close() } }
        }
        super.onDestroy()
    }

    override fun back() { finish() }

    private fun previewIfNeeded() {
        if (!previewPending || !resumed || sources.isEmpty()) return
        previewPending = false
        sources.singleOrNull()?.viewer()?.let { preview(it, true) }
    }

    private fun preview(file: ViewerFile, direct: Boolean = false) {
        val viewer = when {
            isPicture(file.item.name) -> PhotoActivity.intent(this, listOf(file), 0)
            isPdf(file.item.name) -> PdfActivity.intent(this, file)
            else -> DocumentActivity.intent(this, file)
        }
        if (direct) startActivityForResult(viewer, PREVIEW) else startActivity(viewer)
    }

    private fun pick() {
        startActivityForResult(Intent(this, SaveLocationActivity::class.java), FOLDER)
    }

    @Deprecated("Framework Activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PREVIEW && resultCode != RESULT_OK) {
            finish()
            return
        }
        if (requestCode != FOLDER || resultCode != RESULT_OK || data == null) return
        val path = data.getStringExtra("folder") ?: return
        val id = data.getStringExtra("profile")
        val selected = if (id == null) Storage() else {
            val p = book.profile(id) ?: run { toast(msg(R.string.connection_removed)); return }
            Storage(p, data.getStringExtra("share") ?: return)
        }
        target = selected
        folder = path
        if (sources.isNotEmpty()) render()
    }

    private fun showMessage(message: String, error: Boolean) = with(ui) {
        display(scroll(page().apply {
            put(heading(msg(R.string.incoming_title)))
            put(panel().apply {
                put(label(message, 16, if (error) ui.error else ink))
                put(button(msg(if (error) R.string.close else R.string.cancel), false, action = ::back), top = 18)
            }, top = 20)
        }), true)
    }

    private fun render(): Unit = with(ui) {
        val total = sources.sumOf { it.item.size.coerceAtLeast(0) }
        val count = msg(R.string.file_count, sources.size)
        val subtitle = if (sources.any { it.item.size < 0 }) count else count + "   ·   " + formatSize(total)
        val body = page()
        body.put(heading(msg(R.string.incoming_title), subtitle))
        val list = column()
        list.put(panel().apply {
            pad(12, 6)
            sources.take(if (expanded) sources.size else 5).forEachIndexed { index, source ->
                val item = source.item
                val viewer = source.viewer()
                if (index > 0) put(View(this@IncomingActivity).apply { setBackgroundColor(line) }, h = 1)
                put(row().apply {
                    pad(6, 10)
                    val photo = isPicture(source.previewName)
                    put(icon(if (photo) Glyph.IMAGE else Glyph.FILE, if (photo) violet else accent).apply {
                        background = shape(if (photo) tint(violet) else mint, 13)
                    }, 44, 44)
                    flex(column().apply {
                        put(label(item.name, 16, ink, true).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.MIDDLE })
                        source.textSample?.let { sample ->
                            put(label(sample, 14, muted).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END }, top = 5)
                        }
                        val size = if (item.size < 0) msg(R.string.incoming_unknown) else formatSize(item.size)
                        put(label(size + if (viewer == null) "" else "    ·    " + openLabel(source.previewName),
                            13, if (viewer == null) muted else accent), top = 5)
                    }, 12)
                    if (viewer != null) {
                        put(icon(Glyph.NEXT, muted), 19, 19, left = 4)
                        background = ripple(card, 14)
                        isFocusable = true
                        setOnClickListener { preview(viewer) }
                    }
                })
            }
            if (!expanded && sources.size > 5) put(link(msg(R.string.incoming_more, sources.size)) {
                expanded = true
                render()
            })
        })
        list.put(panel().apply {
            put(label(msg(R.string.incoming_destination), 13, muted, true))
            put(row().apply {
                put(icon(if (target.local) Glyph.FOLDER else Glyph.SERVER), 29, 29)
                flex(column().apply {
                    val location = if (target.local && folder.isEmpty()) msg(R.string.local_downloads) else target.display(folder)
                    put(label(location, 16, ink, true))
                    target.profile?.let { put(label(it.protocol.title + " · " + it.server, 13, muted), top = 4) }
                }, 12)
            }, top = 12)
            put(button(msg(R.string.incoming_change), false, action = ::pick), top = 16)
        }, top = 14)
        list.put(label(msg(R.string.copy_details), 13, muted).apply { pad(5, 6) }, top = 6)
        body.put(scroll(list), MATCH, 0, 1f, top = 14)
        body.put(row().apply {
            put(link(msg(R.string.cancel), muted, ::back), WRAP)
            flex(button(msg(R.string.incoming_save_now)) { save() }.apply {
                filterTouchesWhenObscured = true
            }, 12)
        }, top = 10)
        display(body, true)
    }

    private fun save() {
        if (busy || sources.isEmpty()) return
        val dest = target
        val path = folder
        if (dest.local && !canManage() && (path.isNotEmpty() || Build.VERSION.SDK_INT < 29)) {
            toast(msg(R.string.folder_needs_permission))
            pick()
            return
        }
        fun begin() {
            if (busy || !resumed || isFinishing) return
            if (TransferService.current?.running == true) { toast(msg(R.string.already_running)); return }
            busy = true
            val folderPath = if (dest.local && path.isEmpty() && canManage()) downloads.portablePath else path
            val request = IncomingRequest(applicationContext, sources, dest, folderPath)
            try {
                TransferService.start(this, request)
            } catch (e: Exception) {
                busy = false
                toast(e.explain())
                return
            }
            TransferActivity.launch(this)
            finish()
        }
        if (dest.local) begin() else {
            val server = requireNotNull(dest.profile).server
            confirm(msg(R.string.incoming_remote), "$server\n" + dest.display(path) + "\n\n" + msg(R.string.copy_details),
                msg(R.string.confirm_copy), ::begin)
        }
    }
}

/** Internal chooser reuses normal tabs, favorites, storage permission handling and remote sign-in. */
class SaveLocationActivity : MainActivity() {
    private val browsing get() = intent.action == ACTION_BROWSE
    private var openOnce = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openOnce = browsing && savedInstanceState == null
    }

    override fun onResume() {
        super.onResume()
        if (!openOnce) return
        openOnce = false
        val folder = intent.getStringExtra("folder").orEmpty()
        val profile = intent.getStringExtra("profile")
        val place = if (profile == null) {
            Place.Device(if (folder.isEmpty()) File(primaryRoot, Environment.DIRECTORY_DOWNLOADS) else File(folder))
        } else {
            Place.Share(profile, intent.getStringExtra("share").orEmpty(), folder.removePrefix("/").replace('/', '\\'))
        }
        go(workspace.current, place)
    }

    internal companion object {
        private const val ACTION_BROWSE = "cn.duoshelf.SAVED_FOLDER"
        fun open(activity: Screen, request: IncomingRequest) {
            if (request.destination.local && request.folder.isEmpty() && !activity.canManage()) {
                try {
                    activity.startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS))
                    return
                } catch (_: android.content.ActivityNotFoundException) {
                    // A TV without a system downloads UI can still open the app's local file browser.
                }
            }
            val browse = Intent(activity, SaveLocationActivity::class.java).setAction(ACTION_BROWSE)
                .putExtra("folder", request.folder)
            request.destination.profile?.let {
                browse.putExtra("profile", it.id).putExtra("share", request.destination.share)
            }
            activity.startActivity(browse)
        }
    }

    override fun folderPickerBar(): View? = if (browsing) null else with(ui) {
        val tab = workspace.current
        val at = tab.at
        val ready = at.canPaste() && !tab.choosing && !tab.loading && tab.error.isBlank()
        row().apply {
            pad(12, 6)
            background = shape(card, 16)
            put(link(msg(R.string.cancel), muted) { finish() }, WRAP)
            if (!ready) {
                flex(label(msg(R.string.incoming_prompt), 14, accent, true), 14)
            } else flex(button(msg(R.string.incoming_use)) {
                if (tab !== workspace.current || tab.at != at || tab.loading || tab.error.isNotBlank()) {
                    toast(msg(R.string.open_destination))
                    return@button
                }
                val storage = try { storage(at) } catch (e: Exception) { toast(e.explain()); return@button }
                val choice = Intent().putExtra("folder", at.folderPath())
                storage.profile?.let { choice.putExtra("profile", it.id).putExtra("share", storage.share) }
                setResult(RESULT_OK, choice)
                finish()
            }, 12)
        }
    }
}
