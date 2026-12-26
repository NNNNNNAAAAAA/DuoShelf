package cn.k90.smb

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.GridView
import android.widget.TextView
import java.io.File
import java.util.UUID

/** Dedicated QA process. Exercise real lifecycle, paste confirmation, service and history on app-private paths. */
internal class PasteFlowChecks(private val runner: Instrumentation, private val note: (String) -> Unit) {
    private val context = runner.targetContext
    private val app = context.applicationContext as PrivateApp
    private lateinit var screen: MainActivity
    private val tab get() = screen.workspace.current

    private fun ui(action: () -> Unit) {
        var problem: Throwable? = null
        runner.runOnMainSync { try { action() } catch (e: Throwable) { problem = e } }
        problem?.let { throw it }
    }

    private fun waitFor(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 45_000
        while (true) {
            var ok = false
            ui { ok = condition() }
            if (ok) return
            check(SystemClock.uptimeMillis() < deadline) { "Timed out: $label " + TransferService.current?.view()?.info }
            SystemClock.sleep(80)
        }
    }

    private fun View.all(): Sequence<View> = sequence {
        yield(this@all)
        if (this@all is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).all())
    }

    private fun click(label: String) {
        var done = false
        waitFor("button " + label) {
            val text = WindowInspector.getGlobalWindowViews().asSequence().flatMap { it.all() }
                .filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == label }
            if (text != null) {
                var view: View = text
                while (!view.isClickable) view = view.parent as View
                done = view.performClick()
            }
            done
        }
        runner.waitForIdleSync()
    }

    private fun go(at: Place) {
        ui { screen.go(tab, at) }
        waitFor("open " + at) { tab.at == at && !tab.loading }
        check(tab.error.isEmpty()) { tab.error }
        runner.waitForIdleSync()
    }

    private fun ctrl(key: Int) = ui {
        val time = SystemClock.uptimeMillis()
        check(screen.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, key, 0, KeyEvent.META_CTRL_ON)))
    }

    private fun waitComplete(before: Int, batch: Boolean) {
        waitFor("task completion") { TransferService.current?.running == false }
        val job = requireNotNull(TransferService.current)
        val p = job.view()
        check(p.phase == Phase.COMPLETE) { p.phase.toString() + " " + p.info }
        check((job.request is PasteRequest) == batch)
        waitFor("history") { History(context).entries().size > before }
        ui { TransferService.dismiss() }
        runner.waitForIdleSync()
    }

    private fun exerciseFavorites(profile: Profile, login: Login, source: File, local: File) {
        val prefs = FavoriteStore(context)
        val server = Place.Share(profile.id, "sample", "")
        val folder = server.copy(path = "资料")
        fun longPress(name: String) {
            ui {
                val list = screen.frame.all().filterIsInstance<GridView>().single()
                val position = (0 until list.count).single { (list.getItemAtPosition(it) as Entry).item.name == name }
                check(list.onItemLongClickListener!!.onItemLongClick(list,
                    list.getChildAt(position - list.firstVisiblePosition),position,position.toLong()))
            }
            runner.waitForIdleSync()
        }
        go(Place.Device(source))
        longPress(local.name)
        click("添加收藏")
        check(Favorite.Local(local) in prefs.snapshot())
        longPress("图片")
        click("添加收藏")
        fun renameFolder(from: String, to: String) {
            longPress(from)
            click("重命名")
            ui {
                WindowInspector.getGlobalWindowViews().asSequence().flatMap { it.all() }
                    .filterIsInstance<android.widget.EditText>().single { it.isShown }.setText(to)
            }
            click("确定")
            waitFor("favorites follow rename") {
                screen.workspace.localProgress == null && !tab.loading && tab.rows.any { it.item.name == to }
            }
            check(Favorite.Local(File(source, to)) in prefs.snapshot() &&
                Favorite.Local(File(source, from)) !in prefs.snapshot())
        }
        renameFolder("图片", "影集")
        renameFolder("影集", "图片")
        note("Local long-press rename kept the favorite on the right folder")
        go(server)
        longPress("资料")
        click("添加收藏")
        go(folder)
        val name = tab.rows.single().item.name
        val file = folder.favorite(tab.rows.single())!!
        longPress(name)
        click("添加收藏")
        val expected = setOf(Favorite.Local(local),Favorite.Local(File(source,"图片")),folder.favorite()!!,file)
        check(FavoriteStore(context).snapshot() == expected)
        if (android.os.Build.VERSION.SDK_INT >= 30 && !android.os.Environment.isExternalStorageManager()) {
            try {
                app.privateVolume = null
                go(Place.Favorites)
                check(tab.rows.count { it.shortcut is Favorite.Network } == 2 && tab.rows.none { it.file != null })
                val entry = tab.rows.single { it.shortcut == folder.favorite() }
                ui { screen.openShortcut(tab, requireNotNull(entry.shortcut)) }
                waitFor("remote favorite without storage permission") { tab.at == folder && !tab.loading }
                check(tab.rows.single().item.name == name)
                note("No local storage permission: remote favorites and direct folder open passed")
            } finally { app.privateVolume = source.parentFile }
        }
        go(Place.Favorites)
        longPress(name)
        click("打开所在目录")
        waitFor("remote parent") { tab.at == folder && !tab.loading }
        check(tab.rows.single().item.name == name)
        go(Place.Favorites)
        screen.book.disconnect(profile.id)
        waitFor("signed-out bookmarks") { !tab.loading && tab.rows.count { it.origin.startsWith("待登录") } == 2 }
        check(FavoriteStore(context).snapshot() == expected)
        screen.book.remember(profile,login)
        waitFor("signed-in bookmarks") { !tab.loading && tab.rows.none { it.origin.startsWith("待登录") } }
        longPress(name)
        click("取消收藏")
        waitFor("single remote unstar") { !tab.loading && tab.rows.size == 3 }
        check(file !in prefs.snapshot() && Smb.list(login,"sample","资料").items.single().name == name)
        screen.book.disconnect(profile.id, true)
        waitFor("remove saved connection") { !tab.loading && tab.rows.size == 2 }
        check(prefs.snapshot().all { it is Favorite.Local })
        longPress(local.name)
        click("取消收藏")
        waitFor("single local unstar") { !tab.loading && tab.rows.size == 1 }
        longPress("图片")
        click("取消收藏")
        waitFor("all unstarred") { !tab.loading && tab.rows.isEmpty() }
        check(prefs.snapshot().isEmpty() && local.isFile && File(source,"图片").isDirectory)
        screen.book.remember(profile, login)
        note("Phone long press on local/SMB files and folders, open parent, logout, reconnect, removal and unstar passed")
    }

    fun run(login: Login) {
        require(login.server.host in setOf("127.0.0.1","10.0.2.2") && login.user == "fixture")
        val profile = Profile(UUID.randomUUID().toString(),"测试共享",login.server,login.user)
        val book = Connections(context)
        val privateRoot = File(context.filesDir, "qa-" + UUID.randomUUID()).canonicalFile
        check(privateRoot.mkdir())
        val source = File(privateRoot, "原目录").apply { check(mkdir()) }
        val target = File(privateRoot, "新目录").apply { check(mkdir()) }
        app.privateVolume = privateRoot
        val data = ByteArray(1700123) { (it * 199).toByte() }
        val bin = File(source, "多选 + 文件.bin").apply { writeBytes(data) }
        val folder = File(source, "图片").apply { check(mkdir()) }
        File(folder,"图.txt").writeText("双栖文件")
        val history = History(context)
        history.clear()
        check(context.getSharedPreferences("manager",Context.MODE_PRIVATE).edit().putBoolean("askedNotices",true).commit())
        try {
            book.remember(profile, login)
            screen = runner.startActivitySync(Intent(context,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            waitFor("activity") { screen.active && screen.frame.width > 0 }
            exerciseFavorites(profile, login, source, bin)
            go(Place.Device(source))
            ctrl(KeyEvent.KEYCODE_A)
            check(tab.selected.size == 2)
            click("复制")
            val network = Place.Share(profile.id, "scratch", "")
            go(network)
            click("粘贴 2 项")
            click("确认复制")
            waitComplete(0, true)
            check(bin.readBytes().contentEquals(data))
            go(network)
            check(tab.rows.size == 2)
            note("Ctrl+A, local to SMB multi-paste, confirmation, service and history passed")
            ctrl(KeyEvent.KEYCODE_A)
            ctrl(KeyEvent.KEYCODE_X)
            go(Place.Device(target))
            ctrl(KeyEvent.KEYCODE_V)
            click("确认移动")
            waitComplete(1, true)
            check(File(target,bin.name).readBytes().contentEquals(data))
            check(File(target,"图片/图.txt").readText() == "双栖文件")
            check(Smb.list(login,"scratch","").items.isEmpty())
            note("SMB to local verified cut by Ctrl+X/V, originals removed only from RAM fixture")
            go(Place.Share(profile.id,"sample","资料"))
            ui {
                val list = screen.frame.all().filterIsInstance<GridView>().single()
                check(list.onItemLongClickListener!!.onItemLongClick(list, list.getChildAt(0),0,0))
            }
            click("复制")
            go(Place.Device(target))
            click("粘贴 1 项")
            waitComplete(2, false)
            val hash = "ba5648f8a9fd25fc6f20d673ff8416fdeecd83cd41d538d3ba2299f4e7aed362"
            val file = File(target, "DuoShelf-sample.bin")
            check(file.length() == 24L * MIB + 137)
            check(history.entries().first().getString("hash") == hash)
            check(screen.active && screen.store.load() == null)
            go(Place.Transfers)
            waitFor("transfer center") { screen.frame.all().filterIsInstance<TextView>().any { it.text == "传输中心" } }
            note("Long-press copy, single SMB fast paste and digest passed without setup page")
            exerciseExternalApps(runner, screen, profile, privateRoot, note)
            File(context.filesDir,"paste-report.txt").writeText("PASS")
        } finally {
            if (::screen.isInitialized) ui { screen.finish() }
            TransferService.current?.control?.stop(Stop.CANCEL)
            waitFor("stop QA service") { TransferService.current?.running != true }
            runner.waitForIdleSync()
            app.privateVolume = null
            book.disconnect(profile.id,true)
            FavoriteStore(context).set(listOf(Favorite.Local(bin), Favorite.Local(folder), Favorite.Local(File(source,"影集"))), false)
            book.clearTestProfiles(context)
            history.clear()
            check(privateRoot.parentFile == context.filesDir.canonicalFile && privateRoot.name.startsWith("qa-"))
            check(privateRoot.deleteRecursively())
        }
    }
}
