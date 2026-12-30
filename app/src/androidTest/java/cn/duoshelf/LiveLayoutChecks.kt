package cn.duoshelf

import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View.MeasureSpec
import android.widget.ArrayAdapter
import android.widget.GridView
import android.widget.TextView
import java.io.File

internal fun LayoutChecks.exerciseChanges(tab: Tab, profile: Profile, source: File) {
    exerciseGridRestore()
    val backTo = tab.at
    val other = screen.workspace.tabs.single { it !== tab }
    val watched = File(source, "changes").apply { check(mkdir()) }
    repeat(96) { File(watched, "doc-" + (100 + it) + ".txt").writeText("old") }
    fun grid() = screen.frame.all().filterIsInstance<GridView>().first()
    fun jump(place: Place) {
        ui { screen.go(tab, place, false) }
        ready()
        check(tab.at == place && tab.error.isBlank()) { "Watch location " + tab.error }
    }
    fun entryAt(index: Int) = grid().getItemAtPosition(index) as Entry
    fun has(name: String) = tab.rows.any { it.item.name == name }
    fun marker(): Pair<String,Int> {
        val list = grid()
        val n = if (screen.tv) list.selectedItemPosition else list.firstVisiblePosition
        check(n in list.firstVisiblePosition..list.lastVisiblePosition)
        return entryAt(n).item.name to list.getChildAt(n - list.firstVisiblePosition).top
    }
    fun stable(expected: Pair<String,Int>) {
        runner.waitForIdleSync()
        ui {
            check(!screen.tv || grid().hasFocus())
            val actual = marker()
            check(actual == expected) { "Position moved from $expected to $actual" }
        }
    }

    jump(Place.Device(watched))
    ui {
        check(grid().requestFocusFromTouch())
        grid().setSelectionFromTop(38, if (screen.tv) 86 else -17)
    }
    waitFor("position before external changes") {
        grid().firstVisiblePosition > 20 && (!screen.tv || grid().selectedItemPosition == 38)
    }
    lateinit var anchored: Pair<String,Int>
    ui {
        anchored = marker()
        if (screen.tv) key(KeyEvent.KEYCODE_DPAD_RIGHT)
    }
    if (!screen.tv) {
        val prior = screen.favorites.snapshot()
        fun checkStar(count: Int, fast: Boolean) {
            waitFor("scrollbar at $count items") { grid().count == count && grid().isFastScrollEnabled == fast }
            for (add in listOf(true, false)) {
                lateinit var ref: Favorite.Local
                ui {
                    val list = grid()
                    val entry = entryAt(list.firstVisiblePosition + 1)
                    ref = Favorite.Local(requireNotNull(entry.file))
                    val label = (if (add) msg(R.string.add_favorite) + " · " else msg(R.string.remove_favorite) + " · ") + entry.item.name
                    val button = list.getChildAt(1).all().first { it.contentDescription == label }
                    val bounds = Rect(0, 0, button.width, button.height)
                    list.offsetDescendantRectToMyCoords(button, bounds)
                    val gap = list.width - bounds.right
                    val target = button.context.dp(48)
                    check(bounds.width() >= target && bounds.height() >= target)
                    check(gap >= list.verticalScrollbarWidth && gap >= button.context.dp(if (fast) 48 else 24))
                    if (!fast) check(gap < target)
                    if (add) note("Phone list: $count rows, fast=$fast, star width=$target px, trailing gap=$gap px")
                    tapRow(list, button, nearRightEdge = add)
                }
                waitFor("scrolling star toggle") { screen.favorites.snapshot() == if (add) prior + ref else prior }
                stable(anchored)
                check(tab.at == Place.Device(watched) && !tab.choosing)
            }
        }
        checkStar(96, false)
        val extras = List(105) { File(watched, "extra-$it.txt").apply { check(createNewFile()) } }
        checkStar(201, true)
        frame("star-fast-scroll")
        check(extras.last().delete())
        checkStar(200, false)
        note("Phone star: right edge and center taps, exact file and scroll offset across fast scroll changes passed")
    }
    val early = File(watched, "000-new.txt").apply { writeText("new") }
    if (screen.tv) {
        SystemClock.sleep(1450)
        ui {
            check(screen.tvDrawer != null && !has(early.name))
            check(screen.frame.findFocus()?.contentDescription == msg(R.string.copy))
            key(KeyEvent.KEYCODE_DPAD_LEFT)
        }
    }
    waitFor("local create") { has(early.name) }
    stable(anchored)
    check(early.delete())
    waitFor("local delete") { !has(early.name) }
    stable(anchored)
    val edited = File(watched, anchored.first)
    val renamed = File(watched, "doc-175-extra.txt")
    check(edited.renameTo(renamed))
    waitFor("local rename") { has(renamed.name) && !has(edited.name) }
    stable(renamed.name to anchored.second)
    ui {
        early.writeText("one more")
        screen.refresh(tab)
    }
    ready()
    stable(renamed.name to anchored.second)
    // A hyphen sorts before a dot, so the adjacent row is doc-175.txt.
    val next = "doc-175.txt"
    check(renamed.delete())
    waitFor("delete anchor") { !has(renamed.name) }
    stable(next to anchored.second)

    ui {
        tab.choosing = true
        tab.selected += tab.rows.single { it.item.name == next }
        screen.render()
    }
    ready()
    File(watched, next).writeText("changed size")
    waitFor("selection metadata") { tab.selected.singleOrNull()?.item?.size == 12L }
    stable(next to anchored.second)
    check(File(watched, next).delete())
    waitFor("remove stale selection") { tab.selected.isEmpty() }
    ui { screen.back() }
    ready()
    note("Live local create/delete/rename, exact pixel position, manual refresh, neighbour and multi-selection passed")

    val before = early.directoryEntry().item
    val original = File(watched, "previous-content.txt")
    check(early.renameTo(original))
    early.writeText("one more")
    check(early.setLastModified(before.modified))
    check(runCatching { before.checkLocal(early) }.exceptionOrNull() is LocalFailure)
    note("Identical name, length and mtime with a different inode rejected by the local action guard")
    ui {
        screen.settings.edit().putBoolean("liveRefresh",false).apply()
        screen.directories.sync()
    }
    try {
        val deferred = File(watched,"paused.txt").apply { writeText("on another device") }
        SystemClock.sleep(1450)
        ui { check(!has(deferred.name)) }
    } finally {
        ui {
            screen.settings.edit().putBoolean("liveRefresh",true).apply()
            screen.directories.sync()
        }
    }
    waitFor("refresh re-enabled") { has("paused.txt") }
    ui {
        tab.query = "doc-"
        tab.searching = true
        tab.grid = true
        screen.render()
    }
    ready()
    val shownCount = tab.rows.count { it.item.name.startsWith("doc-") }
    val filtered = File(watched,"doc-200.txt").apply { writeText("filtered item") }
    waitFor("filtered grid update") {
        has(filtered.name) && grid().count == shownCount + 1 && tab.query == "doc-" && tab.grid
    }
    ui {
        tab.query = ""
        tab.searching = false
        tab.grid = false
    }
    note("Refresh setting, re-enable catch-up and filtered grid passed")

    // Open a second connection to the in-memory share, never to an actual user share.
    screen.book.login(profile.id).use { login ->
        SmbTree(login, "scratch").use { writer ->
            writer.mkdir("watch")
            writer.mkdir("watch/middle")
            writer.mkdir("watch/zulu")
            jump(Place.Share(profile.id, "scratch", "watch"))
            waitFor("SMB CHANGE_NOTIFY subscription") { has("subscription-1.txt") }
            ui {
                check(grid().requestFocusFromTouch())
                grid().setSelection(0)
            }
            waitFor("SMB focus") { grid().selectedItemPosition == 0 }
            val start = SystemClock.elapsedRealtime()
            writer.mkdir("watch/alpha")
            waitFor("SMB notification / rearm") { has("alpha") && has("subscription-2.txt") }
            val elapsed = SystemClock.elapsedRealtime() - start
            ui { if (screen.tv) check(marker().first == "middle") }
            writer.rename("watch/middle", "watch/zz-renamed", true)
            waitFor("SMB second notification") { has("zz-renamed") && has("subscription-3.txt") }
            ui { if (screen.tv) check(marker().first == "zz-renamed") }
            note("SMB notification visible after $elapsed ms. Automatic rearm and rename passed")

            writer.mkdir("quiet")
            jump(Place.Share(profile.id, "scratch", "quiet"))
            waitFor("silent server accepted subscription") { has("armed.txt") }
            writer.mkdir("quiet/a")
            waitFor("catch-up after lost event") { has("a") }
            val missed = SystemClock.elapsedRealtime()
            writer.mkdir("quiet/b")
            waitFor("fast polling after lost event") { has("b") }
            val delay = SystemClock.elapsedRealtime() - missed
            check(delay < 10_000) { "Lost notification did not switch to fast polling: $delay" }
            note("Silent SMB notification caught and polling confirmed after $delay ms")

            writer.mkdir("poll")
            writer.mkdir("poll/initial")
            jump(Place.Share(profile.id, "scratch", "poll"))
            ui {
                other.enter(Place.Device(watched), false)
                screen.workspace.dual()
                screen.refresh(other)
            }
            ready()
            SystemClock.sleep(1700)
            writer.mkdir("poll/from-other-device")
            val second = File(watched, "from-other-device.txt").apply { writeText("new") }
            waitFor("fallback polling and dual local observer") {
                has("from-other-device") && other.rows.any { it.file == second }
            }
            ui {
                check(screen.workspace.current === tab)
                if (screen.tv) check(grid().hasFocus())
                screen.workspace.dual()
                screen.render()
            }
            ready()
            note("SMB without notifications and a simultaneous local pane refreshed without switching panes")
        }
    }
    jump(backTo)
}

/** Model touch mode explicitly. Requesting D-pad focus for every test would hide
 * GridView's -1 selection on the first frame after returning from another activity. */
private fun LayoutChecks.exerciseGridRestore() {
    ui {
        fun verify(length: Int, index: Int, y: Int, dpad: Boolean) {
            var touch = true
            val list = object : DirectoryGrid(screen) {
                override fun isInTouchMode() = touch
            }
            list.numColumns = 1
            list.adapter = ArrayAdapter(screen, android.R.layout.simple_list_item_1,
                (0 until length).map { "row-$it" })
            list.setSelectionFromTop(index, y)
            touch = !dpad
            val w = 600
            val h = 480
            list.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            list.layout(0, 0, w, h)
            fun checkRow() {
                val row = list.getChildAt(index - list.firstVisiblePosition) as? TextView
                check(row?.text == "row-$index" && row.top - list.paddingTop == y) {
                    "Grid restore ($dpad) expected $index at $y, got " + row?.text + " at " + row?.top
                }
                check(!dpad || list.selectedItemPosition == index)
            }
            checkRow()
            (list.adapter as ArrayAdapter<*>).notifyDataSetChanged()
            list.setSelectionFromTop(index, y)
            list.layout(0, 0, w, h)
            checkRow()
        }
        verify(2, 0, 0, false)
        verify(2, 0, 0, true)
        verify(96, 38, -17, false)
        verify(96, 38, 86, true)
    }
    note("Layout after touch selection: two rows, 96 rows, refresh and switch to D-pad passed")
}
