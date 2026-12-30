package cn.duoshelf

import android.app.Activity
import android.app.Presentation
import android.os.Binder
import android.view.WindowManager
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.GridView
import android.widget.TextView
import java.io.File
import java.util.UUID

/** Render only this test app's decor in its own display and private folder. */
internal class LayoutChecks(internal val runner: Instrumentation, internal val note: (String) -> Unit) {
    private val context = runner.targetContext
    private val app = context.applicationContext as PrivateApp
    internal lateinit var screen: MainActivity
    internal lateinit var viewHost: Presentation
    internal fun <T : Screen> create(clazz: Class<T>, intent: Intent): T {
        val info = context.packageManager.getActivityInfo(intent.component!!,0)
        val activity = clazz.cast(runner.newActivity(clazz, viewHost.context, Binder(), app,
            intent, info, "DuoShelf", null, null, null))!!
        activity.setTheme(R.style.AppTheme)
        runner.callActivityOnCreate(activity, null)
        runner.callActivityOnStart(activity)
        (activity.frame.parent as? ViewGroup)?.removeView(activity.frame)
        viewHost.setContentView(activity.frame)
        return activity
    }
    internal fun release(activity: Screen) {
        runner.callActivityOnStop(activity)
        runner.callActivityOnDestroy(activity)
    }
    internal fun ui(work: () -> Unit) {
        var failure: Throwable? = null
        runner.runOnMainSync { try { work() } catch (e: Throwable) { failure = e } }
        failure?.let { throw it }
    }

    internal fun waitFor(label: String = "screen", condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 18000
        var ok = false
        while (!ok) {
            SystemClock.sleep(60)
            ui { ok = condition() }
            check(SystemClock.uptimeMillis() < deadline) { "Timed out waiting for $label · focus " + screen.frame.findFocus()?.contentDescription }
        }
        runner.waitForIdleSync()
    }

    internal fun ready() = waitFor {
        screen.active && screen.frame.width > 0 && screen.workspace.visible().none { it.loading }
    }
    internal fun View.all(): Sequence<View> = sequence {
        yield(this@all)
        if (this@all is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).all())
    }
    private fun find(label: String): View {
        var view = screen.frame.all().firstOrNull {
            (it as? TextView)?.text?.toString() == label || it.contentDescription == label
        } ?: error("No view $label")
        while (!view.isClickable) view = view.parent as View
        return view
    }

    internal fun key(code: Int, ctrl: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(now,now,action,code,0,if (ctrl) KeyEvent.META_CTRL_ON else 0)
            val consumed = if (ctrl || screen.tvDrawer != null) screen.dispatchKeyEvent(event)
                else viewHost.dispatchKeyEvent(event)
            // Direct dispatch omits ViewRootImpl's fallback focus traversal.
            if (!consumed && action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN)
                screen.frame.findFocus()?.focusSearch(View.FOCUS_DOWN)?.requestFocus(View.FOCUS_DOWN)
        }
    }

    internal fun frame(name: String, activity: Screen = screen) {
        runner.waitForIdleSync()
        SystemClock.sleep(180)
        lateinit var b: Bitmap
        ui {
            val root = activity.frame
            val scale = minOf(1f, (if (app.television) 1152f else 540f) / root.width)
            b = Bitmap.createBitmap((root.width * scale).toInt(), (root.height * scale).toInt(), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(b)
            canvas.scale(scale, scale)
            root.draw(canvas)
        }
        val prefix = if (app.television) "tv" else "ui"
        File(context.filesDir, "$prefix-$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        b.recycle()
    }

    private fun exerciseDrawer(tab: Tab) {
        fun grid() = screen.frame.all().filterIsInstance<GridView>().single()
        fun press(code: Int) { ui { key(code) }; runner.waitForIdleSync() }
        fun focusOn(index: Int) {
            ui {
                val list = grid()
                check(list.requestFocusFromTouch())
                list.setSelection(index)
            }
            waitFor("position $index") { grid().selectedItemPosition == index && grid().selectedView != null }
        }
        fun action(label: String) {
            waitFor("action " + label) {
                val actual = screen.frame.findFocus()?.contentDescription
                screen.tvDrawer != null && actual == label
            }
        }
        fun verify(index: Int) {
            focusOn(index)
            var first = -1
            var top = 0
            ui { first = grid().firstVisiblePosition; top = grid().selectedView!!.top }
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            action(msg(R.string.copy))
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            action(msg(R.string.cut))
            press(KeyEvent.KEYCODE_DPAD_UP)
            action(msg(R.string.copy))
            press(KeyEvent.KEYCODE_DPAD_UP)
            action(msg(R.string.move_to_trash))
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            action(msg(R.string.copy))
            repeat(3) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
            action(msg(R.string.rename))
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            ui {
                val list = grid()
                check(screen.tvDrawer == null && list.hasFocus() && list.selectedItemPosition == index &&
                    list.firstVisiblePosition == first && list.selectedView!!.top == top) {
                    "lost row " + index + ", now " + list.selectedItemPosition + ", scroll " + first + " → " +
                        list.firstVisiblePosition
                }
            }
        }
        check(tab.rows.size >= 100)
        fun burst(index: Int) {
            focusOn(index)
            ui {
                // All keys arrive before the first frame of the drawer. No idle or layout between them.
                key(KeyEvent.KEYCODE_DPAD_RIGHT)
                check(screen.tvDrawer != null && !grid().requestFocus())
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                key(KeyEvent.KEYCODE_DPAD_DOWN)
            }
            action(msg(R.string.multi_select))
            ui {
                key(KeyEvent.KEYCODE_DPAD_UP)
                key(KeyEvent.KEYCODE_DPAD_LEFT)
            }
            waitFor("burst return") { grid().hasFocus() && screen.tvDrawer == null && grid().selectedItemPosition == index }
        }
        burst(0)
        burst(68)
        ui {
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            repeat(5) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
        }
        action(msg(R.string.open_with))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        note("TV file action chooser and return passed")
        focusOn(68)
        ui {
            val list = grid()
            check(list.onItemLongClickListener!!.onItemLongClick(list, list.selectedView, 68, 68L))
            screen.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            check(screen.workspace.clip == null && screen.tvDrawer != null)
        }
        action(msg(R.string.copy))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        note("TV burst Right/Down/Down, blocked background focus and unmatched long-press key-up passed")
        verify(tab.rows.lastIndex)
        verify(56)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        action(msg(R.string.multi_select))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("first selection") { tab.choosing && tab.selected.size == 1 && grid().hasFocus() }
        waitFor("keep row after selection") { grid().selectedItemPosition == 56 }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        waitFor("move to next item") { grid().selectedItemPosition == 57 }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("second selection") { tab.selected.size == 2 && grid().hasFocus() }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        action(msg(R.string.copy))
        frame("actions")
        press(KeyEvent.KEYCODE_DPAD_UP)
        action(msg(R.string.move_to_trash))
        press(KeyEvent.KEYCODE_DPAD_UP)
        action(msg(R.string.compress))
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        action(msg(R.string.cut))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("cut result") { !tab.choosing && screen.workspace.clip?.let { it.move && it.items.size == 2 } == true }
        waitFor("focus after cut") { grid().hasFocus() && grid().selectedItemPosition == 57 }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        action(msg(R.string.choose_target))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        ui {
            screen.workspace.clip = null
            tab.grid = true
            tab.index = 0
            tab.focusIndex = 0
            screen.render()
        }
        waitFor("grid") { grid().hasFocus() && grid().numColumns >= 3 && grid().selectedView != null }
        focusOn(0)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        waitFor("next column") { screen.tvDrawer == null && grid().selectedItemPosition == 1 }
        ui {
            tab.choosing = true
            tab.selected.add(grid().selectedItem as Entry)
            screen.render()
        }
        waitFor("grid selection") { grid().hasFocus() && grid().selectedItemPosition == 1 }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        action(msg(R.string.copy))
        press(KeyEvent.KEYCODE_BACK)
        waitFor("grid back") { screen.tvDrawer == null && grid().hasFocus() && grid().selectedItemPosition == 1 }
        ui {
            tab.grid = false
            tab.choosing = false
            tab.selected.clear()
            screen.render()
        }
        ready()
        note("TV grid: normal Right changes column, selection Right opens actions, Back restores focus")
        note("TV 121 items: right at last/middle row, up/down actions, left exact scroll return, multi-select and cut passed")
    }

    /** Dispatch touches to the list itself so a star cannot swallow taps on the rest of the row. */
    internal fun tapRow(list: GridView, view: View, nearRightEdge: Boolean = false) {
        val point = IntArray(2)
        val parent = IntArray(2)
        view.getLocationInWindow(point)
        list.getLocationInWindow(parent)
        val offset = if (nearRightEdge) view.width - view.context.dp(2).toFloat() else view.width / 2f
        val x = point[0] - parent[0] + offset
        val y = point[1] - parent[1] + view.height / 2f
        check(x in 0f..list.width.toFloat() && y in 0f..list.height.toFloat())
        val start = SystemClock.uptimeMillis()
        for (code in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, start + code * 50, code, x, y, 0)
            try { check(list.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }

    private fun exerciseFavorites(tab: Tab, profile: Profile, source: File, local: File) {
        val folder = tab.at as Place.Share
        val share = folder.copy(path = "")
        val host = share.copy(share = "")
        val remoteFile = folder.favorite(tab.rows.single()) as Favorite.Network
        val legacy = Favorite.Local(source)
        val expected = setOf(legacy, Favorite.Local(local), share.favorite()!!, folder.favorite()!!, remoteFile)
        fun grid() = screen.frame.all().filterIsInstance<GridView>().single()
        fun jump(at: Place) {
            ui { screen.go(tab, at) }
            ready()
            check(tab.at == at && tab.error.isBlank()) { "Cannot open " + at + " " + tab.error }
        }
        fun star(name: String, ref: Favorite, downs: Int) {
            var index = -1
            ui {
                val list = grid()
                index = (0 until list.count).single { (list.getItemAtPosition(it) as Entry).item.name == name }
                check(list.requestFocusFromTouch())
                list.setSelection(index)
            }
            waitFor("position before favorite") { grid().selectedItemPosition == index && grid().selectedView != null }
            if (screen.tv) {
                ui {
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    repeat(downs) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
                }
                waitFor("TV favorite action") { screen.frame.findFocus()?.contentDescription == msg(R.string.add_favorite) }
                if (ref == remoteFile) frame("favorite-menu")
                ui { key(KeyEvent.KEYCODE_DPAD_CENTER) }
            } else ui { tapRow(grid(), find(msg(R.string.add_favorite) + " · " + name)) }
            waitFor("add favorite " + name) {
                ref in screen.favorites.snapshot() && screen.tvDrawer == null &&
                    (!screen.tv || grid().hasFocus() && grid().selectedItemPosition == index)
            }
            check(!tab.loading && !tab.choosing && screen.workspace.clip == null)
        }
        check(screen.favorites.snapshot() == setOf(legacy))
        ui { check(find(msg(R.string.favorite_folder)).performClick()) }
        waitFor("folder star") { folder.favorite() in screen.favorites.snapshot() }
        star(tab.rows.single().item.name, remoteFile, 4)
        frame("starred")
        jump(host)
        star("sample", share.favorite()!!, 0)
        jump(Place.Device(source))
        ui { check(find(msg(R.string.unfavorite_folder)).isActivated) }
        star(local.name, Favorite.Local(local), 4)
        if (!screen.tv) {
            ui {
                val list = grid()
                val icon = find(msg(R.string.remove_favorite) + " · " + local.name)
                check(icon.width >= context.dp(48) && icon.height >= context.dp(48))
                tapRow(list, icon)
            }
            // View dispatches performClick on a later main-loop turn. Verify the rebound view as well as storage.
            waitFor("single tap clears star") {
                Favorite.Local(local) !in screen.favorites.snapshot() &&
                    grid().all().any { it.contentDescription == msg(R.string.add_favorite) + " · " + local.name && !it.isActivated }
            }
            ui { tapRow(grid(), find(msg(R.string.add_favorite) + " · " + local.name)) }
            waitFor("single tap adds star") {
                Favorite.Local(local) in screen.favorites.snapshot() &&
                    grid().all().any { it.contentDescription == msg(R.string.remove_favorite) + " · " + local.name && it.isActivated }
            }
            val revision = FavoriteStore.revision
            ui {
                val list = grid()
                val icon = find(msg(R.string.remove_favorite) + " · " + local.name)
                tapRow(list, icon)
                tapRow(list, icon)
            }
            waitFor("two fast star taps") {
                FavoriteStore.revision >= revision + 2 && Favorite.Local(local) in screen.favorites.snapshot() &&
                    grid().all().any { it.contentDescription == msg(R.string.remove_favorite) + " · " + local.name && it.isActivated }
            }
            check(tab.at == Place.Device(source) && !tab.loading)
            note("Phone quick-star: 48dp target, single and double tap, actual storage and icon state passed")
            frame("quick-star")
        }
        check(FavoriteStore(context).snapshot() == expected) { "A fresh store lost or duplicated a bookmark" }
        jump(Place.Favorites)
        check(tab.rows.size == expected.size && tab.rows.all { it.origin.isNotBlank() })
        check(tab.rows.single { it.shortcut == remoteFile }.item.name == remoteFile.target.path.substringAfterLast('\\'))
        frame("favorites")
        val item = tab.rows.single { it.shortcut == folder.favorite() }
        val index = tab.rows.arranged(tab.order,tab.reverse,"").indexOf(item)
        ui {
            val list = grid()
            val row = list.getChildAt(index - list.firstVisiblePosition)
            if (screen.tv) check(list.performItemClick(row,index,index.toLong())) else tapRow(list,row)
        }
        waitFor("favorite folder direct open") { tab.at == folder && !tab.loading }
        check(tab.rows.single().item.name == remoteFile.target.path.substringAfterLast('\\'))
        val uri = requireNotNull(screen.favoriteFile(remoteFile,profile).intent(screen).data)
        val service = context.contentResolver
        service.openFileDescriptor(uri, "r")!!.use { pfd ->
            check(pfd.statSize == 24L * MIB + 137)
            val block = ByteArray(4096)
            check(android.system.Os.pread(pfd.fileDescriptor, block, 0, block.size, 0) == block.size)
            check(block.indices.all { i -> block[i] == (i * 37 + (i shr 7) + (i shr 14) * 29).toByte() })
        }
        ui { screen.back() }
        ready()
        check(tab.at == Place.Favorites)
        ui { key(KeyEvent.KEYCODE_A, true) }
        ready()
        check(tab.selected.size == expected.size)
        ui { check(find(msg(R.string.remove_favorite)).performClick()) }
        waitFor("favorites cleared") { !tab.loading && !tab.choosing && tab.rows.isEmpty() }
        check(FavoriteStore(context).snapshot().isEmpty() && source.isDirectory && local.isFile)
        jump(folder)
        check(tab.rows.single().item.size == 24L * MIB + 137)
        note("Favorites: legacy local folder, local file, SMB share, subfolder and file, reopen, read and multi-unstar passed")
    }

    fun test(login: Login, television: Boolean) {
        History(context).clear()
        val book = Connections(context)
        book.clearTestProfiles(context)
        val profile = Profile(UUID.randomUUID().toString(), "家庭 NAS", login.server, login.user)
        val root = File(context.filesDir, "qa-" + UUID.randomUUID()).canonicalFile
        check(root.mkdir())
        val source = File(root,"Documents").apply { check(mkdir()) }
        val target = File(root,"Download").apply { check(mkdir()) }
        for (name in listOf("DCIM","Music","Movies","Pictures","Android","Podcasts","录音")) check(File(root,name).mkdir())
        val data = ByteArray(4099) { (it * 199).toByte() }
        val src = File(source,"测试文件.txt").apply { writeBytes(data) }
        if (television) repeat(120) { i ->
            File(source, "旅行记录 " + (i + 1).toString().padStart(3, '0') + ".txt").writeText("双栖文件")
        }
        check(context.packageName == "cn.duoshelf.qa")
        val settings = context.getSharedPreferences("manager", Context.MODE_PRIVATE)
        val oldPaths = settings.getStringSet("favorites", emptySet()).orEmpty().toSet()
        check(settings.edit().putStringSet("favorites", setOf(source.absolutePath)).commit())
        app.privateVolume = root
        app.television = television
        val w = if (television) 1920 else 1080
        val h = if (television) 1080 else 2360
        val density = if (television) 320 else 420
        val reader = ImageReader.newInstance(w,h,PixelFormat.RGBA_8888,3)
        reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
        val manager = context.getSystemService(DisplayManager::class.java)
        val display = manager.createVirtualDisplay("DuoShelfQA", w,h,density, reader.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION)
        try {
            ui {
                viewHost = Presentation(context, display.display, R.style.AppTheme)
                viewHost.window!!.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                viewHost.show()
                screen = create(MainActivity::class.java,Intent(context, MainActivity::class.java))
                checkViewerTasks(screen, television, root)
            }
            ready()
            check(screen.frame.display?.displayId == display.display.displayId)
            val cfg = screen.resources.configuration
            note("Private display " + cfg.screenWidthDp + "x" + cfg.screenHeightDp + "dp TV=" + screen.tv)
            if (!television) ui {
                val bitmap = Bitmap.createBitmap(256,256,Bitmap.Config.ARGB_8888)
                val icon = context.packageManager.getApplicationIcon(context.applicationInfo)
                icon.setBounds(0,0,256,256)
                icon.draw(Canvas(bitmap))
                File(context.filesDir,"ui-icon.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
                bitmap.recycle()
            }
            frame("home")
            ui {
                val home = find(msg(R.string.home))
                check(home.requestFocusFromTouch())
                if (television) {
                    key(KeyEvent.KEYCODE_DPAD_DOWN)
                    check(find(msg(R.string.local)).isFocused) { "D-pad focus did not reach local files" }
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                } else check(find(msg(R.string.local)).performClick())
            }
            ready()
            val space = screen.workspace
            val first = space.current
            check(first.at == Place.Device(root))
            check(first.rows.size == 9) { "Expected 9 folders, received " + first.rows.size + " " + first.error }
            ui {
                val grid = screen.frame.all().filterIsInstance<GridView>().first()
                check(grid.requestFocusFromTouch())
                grid.setSelection(0)
            }
            runner.waitForIdleSync()
            ui {
                val grid = screen.frame.all().filterIsInstance<GridView>().first()
                if (television) {
                    key(KeyEvent.KEYCODE_DPAD_DOWN)
                    check(grid.selectedItemPosition == 1) { "D-pad file selection " + grid.selectedItemPosition }
                } else {
                    val index = first.rows.arranged(first.order,first.reverse,"").indexOfFirst { it.file == source }
                    check(index >= 0)
                    check(grid.performItemClick(grid.getChildAt(index),index,index.toLong()))
                }
            }
            if (television) {
                frame("local")
                ui { screen.go(first, Place.Device(source)) }
            }
            ready()
            check(first.at == Place.Device(source))
            if (!television) frame("local") else exerciseDrawer(first)
            ui {
                check(first.rows.any { it.file == src })
            }
            ready()
            ui {
                first.selected += first.rows.single { it.file == src }
                screen.copySelection(first,false)
                key(KeyEvent.KEYCODE_T, true)
                check(space.tabs.size == 2)
                screen.go(space.current, Place.Device(target))
                space.dual()
                screen.render()
            }
            ready()
            check(space.visible().size == 2)
            if (television) {
                ui { space.select(space.tabs.last()); screen.render() }
                waitFor("paste focus in an empty folder") { find(msg(R.string.paste_count, 1)).hasFocus() }
                ui { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                waitFor("empty folder menu") { screen.frame.findFocus()?.contentDescription == msg(R.string.paste_count, 1) }
                ui { key(KeyEvent.KEYCODE_DPAD_LEFT) }
                waitFor("empty folder return") { screen.tvDrawer == null && find(msg(R.string.paste_count, 1)).hasFocus() }
                ui { key(KeyEvent.KEYCODE_DPAD_CENTER) }
                waitFor("empty folder pasted") { space.clip == null }
                note("TV empty folder focused Paste, Right/Left and center confirmed")
            } else ui { check(find(msg(R.string.paste_count, 1)).performClick()) }
            waitFor { space.localProgress == null && space.visible().none { it.loading } }
            val copied = File(target,src.name)
            check(copied.readBytes().contentEquals(data) && src.readBytes().contentEquals(data))
            val fs = screen.files
            val other = fs.rename(copied,"复制件.txt")
            val removed = fs.trash(other)
            check(!other.exists() && fs.recycled().single().original == other)
            check(fs.restore(removed).readBytes().contentEquals(data))
            check(fs.paste(listOf(other),source,true).single().readBytes().contentEquals(data))
            check(!other.exists())
            note((if (television) "D-pad focus/selection" else "Touch list click") + ", Ctrl+T, two panes, paste, rename, recycle, restore and move passed")
            book.remember(profile,login)
            val remote = Place.Share(profile.id, "", "")
            ui {
                screen.go(first,remote)
                screen.go(space.tabs.last(),Place.Device(root))
            }
            ready()
            check(first.rows.any { it.item.name == "sample" }) { first.error }
            ui { screen.openFolder(first,first.rows.first { it.item.name == "sample" }) }
            ready()
            check(first.rows.any { it.item.name == "资料" }) { first.error }
            frame("dual")
            ui {
                space.select(first)
                key(KeyEvent.KEYCODE_A, true)
                check(first.selected.size == first.rows.size && first.selected.size > 1)
            }
            ready()
            frame("selection")
            if (television) {
                ui {
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    key(KeyEvent.KEYCODE_DPAD_UP)
                }
                waitFor("remote multi-selection delete visible") {
                    val focused = screen.frame.findFocus()
                    screen.tvDrawer != null && focused?.contentDescription == msg(R.string.delete) &&
                        focused.getGlobalVisibleRect(android.graphics.Rect())
                }
                frame("remote-delete")
                ui { key(KeyEvent.KEYCODE_DPAD_LEFT) }
                waitFor("selection intact after closing delete menu") {
                    screen.tvDrawer == null && first.selected.size == first.rows.size
                }
            } else ui { check(find(msg(R.string.delete)).getGlobalVisibleRect(android.graphics.Rect())) }
            note("Remote multi-select Delete visible, no changes sent to sample")
            ui {
                key(KeyEvent.KEYCODE_C, true)
                check(space.clip?.source?.profile == profile && space.clip?.move == false)
            }
            ready()
            ui {
                check(screen.frame.all().filterIsInstance<TextView>().count { it.text == msg(R.string.paste_count, 4) } == 1)
            }
            frame("clipboard")
            if (television) {
                waitFor("copied source") { screen.frame.all().filterIsInstance<GridView>().last().hasFocus() }
                ui { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                waitFor("switch target") { screen.frame.findFocus()?.contentDescription == msg(R.string.switch_panes) }
                ui { key(KeyEvent.KEYCODE_DPAD_CENTER) }
                waitFor("receiver") { screen.frame.all().filterIsInstance<GridView>().first().hasFocus() }
                ui { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                waitFor("pane paste") { screen.frame.findFocus()?.contentDescription == msg(R.string.paste_count, 4) }
                ui { key(KeyEvent.KEYCODE_DPAD_LEFT) }
                note("TV destination pane shows Paste first with one Right press")
            }
            ui {
                check(find(msg(R.string.cancel_paste)).performClick())
                check(space.clip == null)
                val right = space.tabs.last()
                space.select(right)
                val music = right.rows.first { it.item.name == "Music" }
                screen.copySelection(right,true,listOf(music))
                check(space.clip?.source?.local == true && space.clip?.move == true)
            }
            ready()
            ui { check(space.pasteBar(first) != null && space.pasteBar(space.tabs.last()) == null) }
            frame("cut")
            ui {
                check(find(msg(R.string.cancel_paste)).performClick())
                space.select(first)
                space.dual()
                screen.openFolder(first,first.rows.first { it.item.name == "资料" })
            }
            ready()
            frame("remote")
            ui { check(find(msg(R.string.up)).performClick()) }
            ready()
            check(first.at == Place.Share(profile.id,"sample",""))
            ui { screen.openFolder(first, first.rows.first { it.item.name == "资料" }) }
            ready()
            check(first.at == Place.Share(profile.id,"sample","资料"))
            note("Parent navigation to SMB share and return to subdirectory verified")
            exerciseFavorites(first, profile, source, src)
            val live = runCatching { exerciseChanges(first, profile, source) }
            live.exceptionOrNull()?.let { note("Change test failure " + it.message) }
            exercisePhotos(profile, source)
            live.getOrThrow()
            lateinit var detail: TransferActivity
            ui {
                val entry = first.rows.single()
                val item = entry.item
                val at = first.at as Place.Share
                val selection = Selection(profile.id,Remote(profile.server,at.share,child(at.path,item.name)),
                    item.size,History(context).plan(profile))
                detail = create(TransferActivity::class.java,TransferActivity.intent(context,selection))
            }
            waitFor { detail.active && detail.frame.width > 0 && detail.frame.childCount > 0 }
            frame("transfer",detail)
            check(detail.selection!!.size == 24L * MIB + 137)
            ui {
                release(detail)
                viewHost.setContentView(screen.frame)
            }
            ready()
            ui { screen.go(first, Place.Transfers) }
            ready()
            frame("center")
            ui { screen.go(first, Place.NetworkHome) }
            ready()
            frame("connections")
            lateinit var updates: UpdateActivity
            ui { updates = create(UpdateActivity::class.java,Intent(context, UpdateActivity::class.java)) }
            waitFor { updates.active && updates.frame.width > 0 && updates.frame.childCount > 0 }
            frame("updates",updates)
            ui { release(updates); viewHost.setContentView(screen.frame) }
            note("No-share SMB, remote multi-selection, local cut, cross-pane paste controls and advanced settings passed")
        } finally {
            ui {
                if (::viewHost.isInitialized) viewHost.dismiss()
                if (::screen.isInitialized) release(screen)
            }
            book.disconnect(profile.id, true)
            check(settings.edit().putStringSet("favorites", oldPaths).commit())
            context.getSharedPreferences("connections",Context.MODE_PRIVATE).edit().commit()
            runner.waitForIdleSync()
            display.release()
            reader.close()
            app.privateVolume = null
            app.television = false
            check(root.parentFile == context.filesDir.canonicalFile && root.name.startsWith("qa-"))
            root.deleteRecursively()
        }
    }
}
