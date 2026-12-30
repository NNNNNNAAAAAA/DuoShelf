package cn.duoshelf

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.io.IOException

open class MainActivity : Screen() {
    internal open fun folderPickerBar(): View? = null
    internal lateinit var workspace: Workspace
    internal var tvDrawer: TvFileActions? = null
    internal val settings by lazy { getSharedPreferences("manager", MODE_PRIVATE) }
    internal val favorites by lazy { FavoriteStore(this) }
    internal val favoriteObservers = mutableListOf<() -> Unit>()
    private var favoriteVersion = FavoriteStore.revision
    internal val files get() = LocalFiles(volumes())
    internal val primaryRoot get() = volumes().first().root
    internal val directories = DirectoryUpdates(this)
    internal val liveRefresh get() = settings.getBoolean("liveRefresh", true)
    internal val hidden get() = settings.getBoolean("hidden", false)
    internal val spread get() = wide && workspace.pair == null && resources.configuration.screenWidthDp >= 820
    internal val largeSidebar get() = resources.configuration.screenWidthDp >= 1050
    internal val homeColumns get() = if (resources.configuration.screenWidthDp < 355 ||
        wide && workspace.pair != null && resources.configuration.screenWidthDp < 870) 3 else 4

    // The view hierarchy measures ordinary size changes itself. Only rebuild if
    // the navigation, pane arrangement or shortcut grid actually has to change.
    private data class Layout(val wide: Boolean, val spread: Boolean, val sidebar: Boolean, val columns: Int)
    private fun layout() = Layout(wide, spread, largeSidebar,
        if (workspace.visible().any { it.at == Place.Home }) homeColumns else 0)
    private var rendered: Layout? = null
    private val resize = Runnable {
        if (active && !isDestroyed && rendered != layout()) render()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!active || !::workspace.isInitialized) return
        handler.removeCallbacks(resize)
        if (rendered != layout()) handler.postDelayed(resize, 100)
    }

    private var progressText: TextView? = null
    private var taskText: TextView? = null
    private var lastRunning = false
    private var lastJob: TransferJob? = null
    private var updateVersion = 0L
    private var clipboardVersion = 0L
    private var revision = 0L
    private var connectionVersion = Connections.revision

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sorts = SortPreferences(settings)
        workspace = lastNonConfigurationInstance as? Workspace ?:
            WorkspaceState.restore(savedInstanceState?.getByteArray("navigation"), sorts) ?: Workspace(sorts)
        workspace.tabs.forEach { if (it.loading) { it.loading = false; it.generation++ } }
    }

    override fun onRetainNonConfigurationInstance(): Any = workspace
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        WorkspaceState.save(workspace)?.let { outState.putByteArray("navigation", it) }
    }

    override fun onStart() {
        super.onStart()
        Updates.schedule(this)
        workspace.redraw = { refreshAll() }
        lastRunning = TransferService.current?.running == true
        reconcileConnections()
        refreshAll()
        readPending()
        handler.post(tick)
    }

    override fun onResume() {
        super.onResume()
        val target = workspace.permissionTarget
        if (target != null && canManage()) {
            workspace.permissionTarget = null
            go(workspace.current, target)
        }
    }

    override fun onStop() {
        workspace.current.cancelShortcut()
        tvDrawer?.close(false)
        directories.stop()
        workspace.redraw = null
        handler.removeCallbacks(tick)
        handler.removeCallbacks(resize)
        super.onStop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        tvDrawer?.let { return it.dispatch(event) || super.dispatchKeyEvent(event) }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (clipboardKey(event)) return true
            when {
                event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_T -> { workspace.newTab(); render(); return true }
                event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_W -> { workspace.close(workspace.current); render(); return true }
                event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_BUTTON_Y -> {
                    val list = frame.findFocus() as? android.widget.GridView
                    val index = list?.selectedItemPosition ?: -1
                    if (list != null && index in 0 until list.count) {
                        list.onItemLongClickListener?.onItemLongClick(list, list.selectedView, index, list.getItemIdAtPosition(index))
                    } else showWindows()
                    return true
                }
                event.isAltPressed && event.keyCode == KeyEvent.KEYCODE_DPAD_UP -> {
                    val tab = workspace.current
                    parentsOf(tab.at).firstOrNull()?.let { ascend(tab, it) }
                    return true
                }
                event.keyCode == KeyEvent.KEYCODE_F5 -> { refresh(workspace.current); return true }
                event.keyCode == KeyEvent.KEYCODE_BUTTON_L1 || event.keyCode == KeyEvent.KEYCODE_BUTTON_R1 ||
                    (event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_TAB) -> {
                    val tabs = workspace.tabs
                    val delta = if (event.keyCode == KeyEvent.KEYCODE_BUTTON_L1 || event.isShiftPressed) -1 else 1
                    workspace.select(tabs[(tabs.indexOf(workspace.current) + delta + tabs.size) % tabs.size])
                    render()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun reconcileConnections(): Boolean {
        if (connectionVersion == Connections.revision) return false
        connectionVersion = Connections.revision
        RemoteThumbnail.clear()
        val profiles = book.profiles().associateBy { it.id }
        fun gone(place: Place) = place is Place.Share && place.id !in profiles
        workspace.tabs.forEach { tab ->
            if (gone(tab.at)) tab.enter(Place.NetworkHome, false)
            tab.history.removeAll { gone(it.at) }
        }
        workspace.clip?.source?.profile?.let { p ->
            if (profiles[p.id] != p || !book.ready(p.id)) workspace.clip = null
        }
        return true
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val job = TransferService.current
            if (favoriteVersion != FavoriteStore.revision) syncFavorites()
            if (reconcileConnections() || revision != FileClipboard.revision) refreshAll()
            else if ((updateVersion != Updates.revision && workspace.visible().any { it.at == Place.Home }) ||
                clipboardVersion != FileClipboard.version ||
                (workspace.localProgress == null) != (progressText == null) ||
                (job?.running == true) != (taskText != null)) render()
            progressText?.text = workspace.localProgress
            if (job?.running == true) {
                val p = job.view()
                val amount = if (job.request is ArchiveRequest && p.total == 0L) formatSize(p.done)
                    else (p.fraction * 100).toInt().toString() + "%"
                taskText?.text = msg(R.string.active_transfer, job.phaseTitle(p), amount, speed(p.rate), job.request.route)
            } else if (lastRunning || job != null && job !== lastJob) {
                readPending()
                val p = job?.view()
                if (p != null && p.phase != Phase.TUNED) {
                    if (p.phase == Phase.FAILED || p.phase == Phase.RETAINED) {
                        confirm(p.phase.title, p.info, msg(R.string.view_task)) { go(workspace.current, Place.Transfers) }
                    } else toast(job.phaseTitle(p) + if (p.filename.isEmpty()) "" else " · " + p.filename)
                }
            }
            lastJob = job
            lastRunning = job?.running == true
            directories.sync()
            handler.postDelayed(this, 600)
        }
    }

    internal fun readPending() {
        if (TransferService.current?.running == true) return
        async(store::load) {
            val was = workspace.pending
            val broken = workspace.broken
            if (TransferService.current?.running == true) return@async
            workspace.pending = it.getOrNull()
            workspace.broken = it.isFailure
            if (workspace.visible().any { tab -> tab.at == Place.Transfers } ||
                was?.uri != workspace.pending?.uri || broken != workspace.broken) render()
        }
    }

    override fun back() {
        tvDrawer?.let { it.close(); return }
        val tab = workspace.current
        when {
            tab.choosing -> { tab.selected.clear(); tab.choosing = false; render() }
            tab.searching -> { tab.searching = false; tab.query = ""; hideKeyboard(); render() }
            tab.history.isNotEmpty() -> {
                val last = tab.history.removeLast()
                tab.enter(last.at, false)
                tab.index = last.index
                tab.focusIndex = last.focus
                tab.position = last.position
                tab.query = last.query
                tab.searching = tab.query.isNotEmpty()
                refresh(tab)
            }
            tab.at != Place.Home -> { tab.enter(Place.Home, false); render() }
            workspace.pair != null -> { workspace.pair = null; render() }
            workspace.tabs.size > 1 -> { workspace.close(tab); render() }
            else -> finish()
        }
    }

    internal fun go(tab: Tab, target: Place, remember: Boolean = true) {
        workspace.select(tab)
        hideKeyboard()
        if (target.localOnly() && !canManage()) {
            requestStorage(target)
            return
        }
        if (target is Place.Share && !book.ready(target.id)) {
            val p = book.profile(target.id)
            if (p == null) { toast(msg(R.string.connection_removed)); return }
            connectionForm(tab, p) { go(tab, target) }
            return
        }
        if (target == Place.Home) tab.history.clear()
        directories.views[tab]?.save?.invoke()
        tab.enter(target, remember && target != Place.Home)
        refresh(tab)
    }

    private fun Place.localOnly() = this is Place.Device || this is Place.Kind || this == Place.Bin

    internal fun requestStorage(target: Place) {
        val reason = if (Build.VERSION.SDK_INT < 29) msg(R.string.storage_legacy_reason)
            else msg(R.string.storage_reason)
        confirm(msg(R.string.allow_files), reason, msg(R.string.grant_access)) {
            workspace.permissionTarget = target
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    val page = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                    try { startActivity(page) } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                } else {
                    requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 91)
                }
            } catch (_: Exception) {
                workspace.permissionTarget = null
                toast(msg(R.string.storage_settings_missing))
            }
        }
    }

    internal fun refreshAll() {
        workspace.visible().forEach { refresh(it, false) }
        render()
    }

    internal fun refresh(tab: Tab, draw: Boolean = true) {
        val place = tab.at
        if (place is Place.Share || place.localOnly() || place == Place.Favorites) {
            directories.views[tab]?.save?.invoke()
            val version = ++tab.generation
            tab.loading = true
            tab.error = ""
            val showHidden = hidden
            async({
                if (place.localOnly() && !canManage()) throw LocalFailure(msg(R.string.grant_storage_first))
                var detail = ""
                val rows = when (place) {
                    is Place.Device -> localDirectory(place, showHidden)
                    is Place.Kind -> categoryFiles(place.type, showHidden)
                    is Place.Share -> book.login(place.id).use {
                        val listing = Network.list(it, place.share, place.path)
                        detail = listing.protocol
                        listing.items.entries(showHidden)
                    }
                    Place.Bin -> files.recycled().map { r ->
                        Entry(Item(r.original.name, r.entry.isDirectory, r.entry.length(), r.date), r.entry, r)
                    }
                    Place.Favorites -> favoriteRows()
                    else -> emptyList()
                }
                rows to detail
            }) { result ->
                if (tab.generation != version) return@async
                tab.loading = false
                tab.replaceRows(result.getOrNull()?.first.orEmpty())
                tab.protocol = result.getOrNull()?.second.orEmpty()
                tab.error = result.exceptionOrNull()?.explain().orEmpty()
                if (tab in workspace.visible()) render()
            }
        }
        if (draw) render()
        if (place == Place.Transfers && draw) readPending()
    }

    internal fun showFiles(tab: Tab, target: Place.Share, listing: Listing) {
        workspace.select(tab)
        directories.views[tab]?.save?.invoke()
        tab.enter(target)
        tab.protocol = listing.protocol
        tab.rows = listing.items.entries(hidden)
        render()
    }

    internal fun newSystemWindow() {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
            Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT
        try { startActivity(Intent(this, MainActivity::class.java).addFlags(flags)) }
        catch (_: Exception) { workspace.newTab(); render() }
    }

    internal fun localWork(title: String, consume: FileClip? = null, work: ((String, Long) -> Unit) -> Unit) {
        val state = workspace
        if (state.localProgress != null) { toast(msg(R.string.local_task_active)); return }
        state.localProgress = title
        state.stopped = false
        render()
        background.execute {
            var bytes = 0L
            val result = runCatching {
                work { name, read ->
                    if (state.stopped) throw Stopped()
                    bytes += read
                    state.localProgress = title + "  " + formatSize(bytes) + "  ·  " + name
                }
            }
            handler.post {
                state.localProgress = null
                FileClipboard.filesChanged()
                if (result.isSuccess) {
                    if (consume != null && state.clip === consume) state.clip = null
                    state.tabs.forEach { it.choosing = false; it.selected.clear() }
                }
                val failure = result.exceptionOrNull()
                val message = when (failure) {
                    null -> msg(R.string.operation_done, title)
                    is Stopped -> msg(R.string.stopped_keep_completed)
                    is IOException -> if (failure is LocalFailure) failure.explain() else msg(R.string.local_task_failed)
                    else -> failure.explain()
                }
                toast(message)
                state.redraw?.invoke()
            }
        }
    }

    internal fun render() {
        if (!active || isFinishing) return
        rendered = layout()
        tvDrawer?.close(false)
        updateVersion = Updates.revision
        clipboardVersion = FileClipboard.version
        revision = FileClipboard.revision
        taskText = null
        progressText = null
        directories.beforeLayout()
        favoriteObservers.clear()
        val body = ui.column()
        val outer = if (wide) ui.row() else null
        val tabs = workspace.visible()
        if (workspace.tabs.size > 1 && workspace.pair == null) body.put(tabBar())
        if (workspace.localProgress != null) body.put(ui.row().apply {
            pad(14, 3)
            background = ui.shape(ui.mint, 14)
            progressText = ui.label(workspace.localProgress.orEmpty(), 13, ui.accent, true).apply { singleLineEnd() }
            flex(progressText!!)
            put(ui.link(msg(R.string.stop), ui.error) { workspace.stopped = true }, WRAP)
        })
        if (TransferService.current?.running == true) body.put(ui.row().apply {
            pad(14, 3)
            background = ui.ripple(ui.mint, 14)
            taskText = ui.label(msg(R.string.show_progress), 14, ui.accent, true).apply { singleLineEnd() }
            flex(taskText!!)
            put(ui.icon(Glyph.NEXT), 20, 20)
            minimumHeight = dp(45)
            isFocusable = true
            setOnClickListener { TransferActivity.launch(this@MainActivity) }
        })
        val panes = if (wide) ui.row() else ui.column()
        for ((i, tab) in tabs.withIndex()) {
            if (i > 0) {
                val divider = View(this).apply { setBackgroundColor(ui.line) }
                if (wide) panes.put(divider, 2, MATCH) else panes.put(divider, MATCH, 2)
            }
            val content = when (tab.at) {
                Place.Home -> homePage(tab)
                Place.NetworkHome -> remotePage(tab)
                Place.Transfers -> tasksPage(tab)
                else -> directoryPage(tab)
            }
            if (wide) panes.put(content, 0, MATCH, 1f) else panes.put(content, MATCH, 0, 1f)
        }
        body.put(panes, MATCH, 0, 1f)
        folderPickerBar()?.let { body.put(it) }
        if (outer != null) {
            outer.put(sidebar(), if (largeSidebar) 178 else 136, MATCH)
            outer.put(body, 0, MATCH, 1f)
            display(outer)
        } else {
            body.put(bottomBar())
            display(body)
        }
        directories.sync()
    }

    internal fun syncFavorites(forceRender: Boolean = false) {
        favoriteVersion = FavoriteStore.revision
        val tabs = workspace.tabs.filter { it.at == Place.Favorites }
        tabs.forEach { refresh(it, false) }
        if (forceRender || workspace.visible().any { it in tabs || it.choosing }) render()
        else favoriteObservers.forEach { it() }
    }
}
