package cn.k90.smb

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
import android.view.View
import android.view.ViewGroup
import android.widget.GridView
import android.widget.TextView
import java.io.File
import java.util.UUID

/** Render only this test app's decor in its own display and private folder. */
internal class LayoutChecks(private val runner: Instrumentation, private val note: (String) -> Unit) {
    private val context = runner.targetContext
    private val app = context.applicationContext as PrivateApp
    private lateinit var screen: MainActivity
    private lateinit var viewHost: Presentation
    private fun <T : Screen> create(clazz: Class<T>, intent: Intent): T {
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
    private fun release(activity: Screen) {
        runner.callActivityOnStop(activity)
        runner.callActivityOnDestroy(activity)
    }
    private fun ui(work: () -> Unit) {
        var failure: Throwable? = null
        runner.runOnMainSync { try { work() } catch (e: Throwable) { failure = e } }
        failure?.let { throw it }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 18000
        var ok = false
        while (!ok) {
            SystemClock.sleep(60)
            ui { ok = condition() }
            check(SystemClock.uptimeMillis() < deadline) { "Timed out waiting for screen" }
        }
        runner.waitForIdleSync()
    }

    private fun ready() = waitFor {
        screen.active && screen.frame.width > 0 && screen.workspace.visible().none { it.loading }
    }
    private fun View.all(): Sequence<View> = sequence {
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

    private fun key(code: Int, ctrl: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(now,now,action,code,0,if (ctrl) KeyEvent.META_CTRL_ON else 0)
            val consumed = if (ctrl) screen.dispatchKeyEvent(event) else viewHost.dispatchKeyEvent(event)
            // Direct dispatch omits ViewRootImpl's fallback focus traversal.
            if (!consumed && action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN)
                screen.frame.findFocus()?.focusSearch(View.FOCUS_DOWN)?.requestFocus(View.FOCUS_DOWN)
        }
    }

    private fun frame(name: String, activity: Screen = screen) {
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

    fun test(login: Login, television: Boolean) {
        val book = Connections(context)
        book.profiles().filter { it.server.host == "127.0.0.1" }.forEach { book.disconnect(it.id, true) }
        val profile = Profile(UUID.randomUUID().toString(), "家庭 NAS", login.server, login.user)
        val root = File(context.filesDir, "qa-" + UUID.randomUUID()).canonicalFile
        check(root.mkdir())
        val source = File(root,"Documents").apply { check(mkdir()) }
        val target = File(root,"Download").apply { check(mkdir()) }
        for (name in listOf("DCIM","Music","Movies","Pictures","Android","Podcasts","录音")) check(File(root,name).mkdir())
        val data = ByteArray(4099) { (it * 199).toByte() }
        val src = File(source,"测试文件.txt").apply { writeBytes(data) }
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
            }
            ready()
            check(screen.frame.display?.displayId == display.display.displayId)
            val cfg = screen.resources.configuration
            note("Private display " + cfg.screenWidthDp + "x" + cfg.screenHeightDp + "dp TV=" + screen.tv)
            frame("home")
            ui {
                val home = find("首页")
                check(home.requestFocusFromTouch())
                if (television) {
                    key(KeyEvent.KEYCODE_DPAD_DOWN)
                    check(find("本机").isFocused) { "D-pad focus did not reach local files" }
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                } else check(find("本机").performClick())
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
            if (!television) frame("local")
            ui {
                check(first.rows.any { it.file == src })
            }
            ready()
            ui {
                first.selected += src
                screen.localClipboard(first,false)
                key(KeyEvent.KEYCODE_T, true)
                check(space.tabs.size == 2)
                screen.go(space.current, Place.Device(target))
                space.dual()
                screen.render()
            }
            ready()
            check(space.visible().size == 2)
            ui { check(find("粘贴 1 项").performClick()) }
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
                space.dual()
                screen.openFolder(first,first.rows.first { it.item.name == "资料" })
            }
            ready()
            frame("remote")
            ui { check(find("上一级").performClick()) }
            ready()
            check(first.at == Place.Share(profile.id,"sample",""))
            ui { screen.openFolder(first, first.rows.first { it.item.name == "资料" }) }
            ready()
            check(first.at == Place.Share(profile.id,"sample","资料"))
            note("Parent navigation to SMB share and return to subdirectory verified")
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
            ui { screen.go(first, Place.NetworkHome) }
            ready()
            frame("connections")
            lateinit var updates: UpdateActivity
            ui { updates = create(UpdateActivity::class.java,Intent(context, UpdateActivity::class.java)) }
            waitFor { updates.active && updates.frame.width > 0 && updates.frame.childCount > 0 }
            frame("updates",updates)
            ui { release(updates); viewHost.setContentView(screen.frame) }
            note("No-share SMB login, share entry, directory and single-file settings passed")
        } finally {
            ui {
                if (::viewHost.isInitialized) viewHost.dismiss()
                if (::screen.isInitialized) release(screen)
            }
            book.disconnect(profile.id, true)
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
