package cn.duoshelf

import android.os.FileObserver
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class DirectorySnapshot(val rows: List<Entry>, val shown: List<Entry>)

internal class DirectoryView(
    val save: () -> Unit,
    val busy: () -> Boolean,
    val update: (DirectorySnapshot?, String) -> Unit
)

internal fun List<Item>.entries(hidden: Boolean) = asSequence()
    .filter { hidden || !it.name.startsWith('.') }.map { Entry(it) }.toList()

internal fun MainActivity.localDirectory(place: Place.Device, hidden: Boolean): List<Entry> {
    if (!canManage()) throw LocalFailure(msg(R.string.grant_storage_first))
    return files.list(place.folder, hidden).map { it.directoryEntry() }
}

/** All scheduling and view updates are serialized on the UI thread. I/O never runs there. */
internal class DirectoryUpdates(private val screen: MainActivity) {
    val views = mutableMapOf<Tab, DirectoryView>()
    private val open = mutableMapOf<Tab, Watch>()

    companion object {
        // Slow or unavailable servers should not monopolize Screen's interactive executor.
        private val workers = Executors.newFixedThreadPool(2)
    }

    fun beforeLayout() {
        views.values.forEach { it.save() }
        views.clear()
    }

    fun stop() {
        // Save once. A hidden grid can change selection as another activity switches input mode.
        beforeLayout()
        open.values.forEach { it.close() }
        open.clear()
    }

    fun sync() {
        val enabled = screen.active && !screen.isFinishing && screen.liveRefresh
        val tabs = if (enabled) screen.workspace.visible() else emptyList()
        val old = open.iterator()
        while (old.hasNext()) {
            val (tab, watch) = old.next()
            if (tab !in tabs || tab !in views || !watch.current()) {
                watch.close()
                old.remove()
            }
        }
        for (tab in tabs) {
            if (tab !in views || tab.loading || tab.error.isNotEmpty()) continue
            val place = tab.at
            if (place !is Place.Device && place !is Place.Share) continue
            open.getOrPut(tab) { Watch(tab, place) }.poll()
        }
    }

    /** The drawer and dialogs still refer to objects in the list as it was when opened. */
    private fun blocked(view: DirectoryView) = screen.tvDrawer != null || view.busy() ||
        (screen.window.decorView.isAttachedToWindow && !screen.hasWindowFocus()) ||
        screen.workspace.localProgress != null

    private inner class Watch(private val tab: Tab, private val place: Place) {
        private val generation = tab.generation
        private val revision = Connections.revision
        private val hidden = screen.hidden
        private val dirty = AtomicBoolean()
        private val remote = (place as? Place.Share)?.let { RemoteChanges(it, screen.book) }
        private val smb = place is Place.Share && place.share.isNotEmpty() &&
            screen.book.profile(place.id)?.isSmb == true
        private var due = now() + when {
            place is Place.Device || smb -> 450L // Close the gap between opening and subscribing.
            place is Place.Share && place.share.isEmpty() -> 12_000L
            else -> 4_800L
        }
        private var missedChange = false
        private var failures = 0
        private var warning = ""
        private var running = false
        @Volatile private var closed = false

        @Suppress("DEPRECATION")
        private val observer = (place as? Place.Device)?.let {
            val flags = FileObserver.CREATE or FileObserver.DELETE or FileObserver.CLOSE_WRITE or
                FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.DELETE_SELF or
                FileObserver.MOVE_SELF or FileObserver.ATTRIB
            object : FileObserver(it.folder.absolutePath, flags) {
                override fun onEvent(event: Int, path: String?) { dirty.set(true) }
            }.also { watcher -> runCatching { watcher.startWatching() } }
        }

        fun current() = !closed && tab.at == place && tab.generation == generation &&
            hidden == screen.hidden && (remote == null || revision == Connections.revision)

        fun close() {
            closed = true
            observer?.stopWatching()
            if (!running && remote != null) workers.execute { remote.close() }
        }

        private fun now() = SystemClock.elapsedRealtime()

        fun poll() {
            if (running || closed) return
            val view = views[tab] ?: return
            if (blocked(view)) return
            if (warning.isNotEmpty()) view.update(null, warning)
            if (now() < due && (failures != 0 || !dirty.get() && remote?.notified != true)) return
            dirty.set(false)
            running = true
            val armed = remote?.watching == true
            val signal = remote?.notified == true
            val previous = tab.rows
            val order = tab.order
            val reverse = tab.reverse
            val query = tab.query
            workers.execute {
                if (closed) {
                    remote?.close()
                    return@execute
                }
                val result = runCatching {
                    val next = when (place) {
                        is Place.Device -> screen.localDirectory(place, hidden)
                        else -> checkNotNull(remote).read().entries(hidden)
                    }
                    if (next == previous) null else DirectorySnapshot(next, next.arranged(order, reverse, query))
                }.onFailure { remote?.close() }
                screen.handler.post {
                    running = false
                    if (closed) {
                        if (remote != null) workers.execute { remote.close() }
                        return@post
                    }
                    if (!screen.active || !screen.liveRefresh || !current() || tab !in screen.workspace.visible()) return@post
                    val target = views[tab] ?: return@post
                    if (blocked(target) || tab.rows !== previous || order != tab.order || reverse != tab.reverse ||
                        query != tab.query) {
                        dirty.set(true)
                        return@post
                    }
                    val error = result.exceptionOrNull()
                    if (error != null) {
                        failures++
                        val retry = error.retryable()
                        due = if (retry) now() + (3_000L shl failures.coerceAtMost(4)) else Long.MAX_VALUE
                        warning = if (retry) msg(R.string.refresh_failed) else msg(R.string.refresh_paused)
                        target.update(null, warning)
                    } else {
                        failures = 0
                        warning = ""
                        // A server can accept a watch and silently miss a change. Check once
                        // soon after arming and then periodically. Prefer shorter polls if a
                        // check finds an unreported change, until another real event arrives.
                        if (signal) missedChange = false
                        else if (armed && result.getOrNull() != null && remote?.notified == false) missedChange = true
                        due = now() + when {
                            remote == null -> 12_000L
                            smb && (!armed || !remote.watching || missedChange) -> 2_400L
                            smb -> 12_000L
                            place is Place.Share && place.share.isEmpty() -> 12_000L
                            else -> 4_800L
                        }
                        target.update(result.getOrNull(), "")
                    }
                }
            }
        }
    }
}
