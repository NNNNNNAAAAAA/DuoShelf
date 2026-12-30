package cn.duoshelf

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

    private fun hasDialogTitle(title: String) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.hasWindowFocus() }.flatMap { it.all() }
        .filterIsInstance<TextView>().any { it.isShown && it.text.toString() == title }

    private fun click(label: String) {
        waitFor("button " + label) {
            // A dialog and the underlying toolbar may both say "Compress" or "Delete".
            val button = WindowInspector.getGlobalWindowViews().asSequence()
                .filter { it.hasWindowFocus() }.flatMap { it.all() }.filterIsInstance<TextView>()
                .filter { it.isShown && it.text.toString() == label }
                .mapNotNull { text ->
                    generateSequence<View>(text) { it.parent as? View }.firstOrNull { it.isClickable && it.isEnabled }
                }.firstOrNull()
            button?.performClick() == true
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

    private fun longPress(name: String) {
        ui {
            val list = screen.frame.all().filterIsInstance<GridView>().single()
            val position = (0 until list.count).single { (list.getItemAtPosition(it) as Entry).item.name == name }
            check(list.onItemLongClickListener!!.onItemLongClick(list,
                list.getChildAt(position - list.firstVisiblePosition),position,position.toLong()))
        }
        runner.waitForIdleSync()
    }

    private fun exerciseFavorites(profile: Profile, login: Login, source: File, local: File) {
        val prefs = FavoriteStore(context)
        val server = Place.Share(profile.id, "sample", "")
        val folder = server.copy(path = "资料")
        go(Place.Device(source))
        longPress(local.name)
        click(msg(R.string.add_favorite))
        check(Favorite.Local(local) in prefs.snapshot())
        longPress("图片")
        click(msg(R.string.add_favorite))
        fun renameFolder(from: String, to: String) {
            longPress(from)
            click(msg(R.string.rename))
            ui {
                WindowInspector.getGlobalWindowViews().asSequence().flatMap { it.all() }
                    .filterIsInstance<android.widget.EditText>().single { it.isShown }.setText(to)
            }
            click(msg(R.string.ok))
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
        click(msg(R.string.add_favorite))
        go(folder)
        val name = tab.rows.single().item.name
        val file = folder.favorite(tab.rows.single())!!
        longPress(name)
        click(msg(R.string.add_favorite))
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
        click(msg(R.string.open_containing))
        waitFor("remote parent") { tab.at == folder && !tab.loading }
        check(tab.rows.single().item.name == name)
        go(Place.Favorites)
        screen.book.disconnect(profile.id)
        waitFor("signed-out bookmarks") { !tab.loading && tab.rows.count { it.origin.startsWith(msg(R.string.sign_in_needed)) } == 2 }
        check(FavoriteStore(context).snapshot() == expected)
        screen.book.remember(profile,login)
        waitFor("signed-in bookmarks") { !tab.loading && tab.rows.none { it.origin.startsWith(msg(R.string.sign_in_needed)) } }
        longPress(name)
        click(msg(R.string.remove_favorite))
        waitFor("single remote unstar") { !tab.loading && tab.rows.size == 3 }
        check(file !in prefs.snapshot() && Smb.list(login,"sample","资料").items.single().name == name)
        screen.book.disconnect(profile.id, true)
        waitFor("remove saved connection") { !tab.loading && tab.rows.size == 2 }
        check(prefs.snapshot().all { it is Favorite.Local })
        longPress(local.name)
        click(msg(R.string.remove_favorite))
        waitFor("single local unstar") { !tab.loading && tab.rows.size == 1 }
        longPress("图片")
        click(msg(R.string.remove_favorite))
        waitFor("all unstarred") { !tab.loading && tab.rows.isEmpty() }
        check(prefs.snapshot().isEmpty() && local.isFile && File(source,"图片").isDirectory)
        screen.book.remember(profile, login)
        note("Phone long press on local/SMB files and folders, open parent, logout, reconnect, removal and unstar passed")
    }

    private fun exerciseRemoteDelete(profile: Profile, login: Login) {
        require(login.server.host in setOf("127.0.0.1", "10.0.2.2") && login.user == "fixture")
        val at = Place.Share(profile.id, "scratch", "确认测试")
        val parent = at.folderPath()
        val name = "A + 文件.bin"
        val keep = "B.bin"
        fun labels() = WindowInspector.getGlobalWindowViews().asSequence()
            .filter { it.hasWindowFocus() }.flatMap { it.all() }
            .filterIsInstance<TextView>().filter { it.isShown }.toList()
        fun confirmReady(needle: String) {
            waitFor("remote delete confirmation") {
                val texts = labels()
                check(texts.none { it.text == msg(R.string.got_it) }) { texts.map { it.text }.joinToString(" | ") }
                texts.any { it.text == msg(R.string.confirm_delete) } && texts.any {
                    it.text.contains(needle) && it.text.contains("scratch/确认测试/") &&
                        it.text.contains(profile.server.toString()) && it.text.contains(msg(R.string.delete_server_warning))
                } && texts.any { it.text == msg(R.string.cancel) && it.isFocused }
            }
        }
        fun key(code: Int) = ui {
            for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
                screen.dispatchKeyEvent(KeyEvent(action, code))
        }
        fun done(count: Int) {
            waitFor("remote deletion complete") {
                val texts = labels()
                check(texts.none { it.text == msg(R.string.got_it) }) { texts.map { it.text }.joinToString(" | ") }
                !tab.loading && FileClipboard.progress == null && !tab.choosing && tab.rows.size == count
            }
        }
        SmbTree(login, "scratch").use { tree ->
            fun make(leaf: String) = tree.write("$parent/$leaf", 4, {}) { it.write(byteArrayOf(4,3,2,1)) }
            tree.mkdir(parent)
            make(name)
            make(keep)
            go(at)
            ui {
                check(!screen.canDeleteRemote(at.copy(share = "", path = ""), tab.rows))
                check(!screen.canDeleteRemote(at, emptyList()))
            }
            longPress(name)
            click(msg(R.string.delete))
            confirmReady(name)
            click(msg(R.string.cancel))
            check(tree.children(parent).size == 2)
            longPress(name)
            click(msg(R.string.delete))
            confirmReady(name)
            val original = tree.children(parent).single { it.name == name }
            tree.remove("$parent/$name", false, null, Control())
            make(name)
            val replacement = tree.children(parent).single { it.name == name }
            check(replacement.fileId != original.fileId && replacement.size == original.size)
            click(msg(R.string.confirm_delete))
            waitFor("known replacement blocked") { labels().any { it.text.contains(msg(R.string.delete_changed)) } }
            click(msg(R.string.got_it))
            done(2)
            check(tree.children(parent).contains(replacement))
            note("Phone remote delete: share root protected, cancel kept files, same-size same-name replacement blocked")

            val saved = Favorite.Network(at.copy(path = child(at.path, name)), false)
            val sibling = Favorite.Network(at.copy(path = child(at.path, keep)), false)
            ui {
                screen.favorites.set(listOf(saved, sibling), true)
                screen.workspace.clip = FileClip(Storage(profile, at.share), tab.rows.map { Picked(joinPath(parent, it.item.name), it.item) }, false)
                app.television = true
                tab.grid = false
                screen.render()
            }
            runner.waitForIdleSync()
            ui {
                val grid = screen.frame.all().filterIsInstance<GridView>().single()
                grid.requestFocusFromTouch()
                grid.setSelection(0)
            }
            waitFor("tv focused first file") {
                val grid = screen.frame.all().filterIsInstance<GridView>().single()
                grid.hasFocus() && grid.selectedItemPosition == 0 && (grid.selectedItem as Entry).item.name == name
            }
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            key(KeyEvent.KEYCODE_DPAD_UP)
            waitFor("one up to Delete") {
                screen.tvDrawer != null && screen.frame.findFocus()?.contentDescription == msg(R.string.delete)
            }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            confirmReady(name)
            click(msg(R.string.confirm_delete))
            done(1)
            check(tree.children(parent).single().name == keep)
            ui {
                check(saved !in screen.favorites.snapshot() && sibling in screen.favorites.snapshot())
                check(screen.workspace.clip?.items?.single()?.item?.name == keep)
                app.television = false
                screen.render()
            }
            note("TV RIGHT UP CENTER: Delete reached directly, default Cancel, only reviewed entry and stale shortcut cleared")

            tree.mkdir("$parent/相册")
            make("相册/.隐藏")
            make("相册/图.jpg")
            go(at)
            ctrl(KeyEvent.KEYCODE_A)
            check(tab.selected.size == 2)
            click(msg(R.string.delete))
            confirmReady(msg(R.string.hidden_count, 1))
            tree.write("$parent/相册/刚到", 0, {}) { }
            click(msg(R.string.confirm_delete))
            waitFor("nested new arrival blocked") { labels().any { it.text.contains(msg(R.string.delete_changed)) } }
            click(msg(R.string.got_it))
            done(2)
            check(tree.children("$parent/相册").size == 3 && tree.children(parent).any { it.name == keep })
            ctrl(KeyEvent.KEYCODE_A)
            click(msg(R.string.delete))
            confirmReady(msg(R.string.file_count, 4) + " · " + msg(R.string.folder_count_recursive, 1))
            click(msg(R.string.confirm_delete))
            done(0)
            check(tree.children(parent).isEmpty())
            ui { check(screen.favorites.snapshot().isEmpty() && screen.workspace.clip == null) }
            note("Phone multi-delete: hidden count, new descendant blocked entire batch, confirmed post-order removal passed")
        }
    }

    /** Signed-in synthetic, memory-only scratch share. No production share or path is accepted. */
    private fun checkIncomingCopy(profile: Profile, login: Login) {
        require(login.server.host in setOf("127.0.0.1", "10.0.2.2") && login.user == "fixture")
        val prefix = "接收-" + UUID.randomUUID().toString().take(8)
        val data = listOf(ByteArray(131073) { (it * 199).toByte() }, "另一份资料".toByteArray())
        val sources = data.map { bytes ->
            IncomingFile(Item("$prefix.bin", false, bytes.size.toLong(), 0), text = bytes)
        }
        val tick = History(context).entries().size
        ui {
            TransferService.start(screen, IncomingRequest(app, sources, Storage(profile, "scratch"), ""))
        }
        waitFor("save incoming files to test share") { TransferService.current?.running == false }
        val result = checkNotNull(TransferService.current).view()
        check(result.phase == Phase.COMPLETE) { result.info }
        waitFor("incoming copy history") { History(context).entries().size > tick }
        val record = History(context).entries().first()
        check(record.getString("protocol").startsWith("SHARED → ") && record.getInt("items") == 2)
        check(!record.toString().contains("content://"))
        SmbTree(login, "scratch").use { tree ->
            for ((i, bytes) in data.withIndex()) {
                val name = if (i == 0) "$prefix.bin" else "$prefix (1).bin"
                tree.reader("/$name").use { file ->
                    check(file.digest(bytes.size.toLong(), Control()).sha == sha256().digest(bytes).hex())
                }
            }
        }
        ui { TransferService.dismiss() }
        note("Incoming copy to RAM-only SMB: same-name files, independent SHA-256 and history passed")
    }

    fun run(login: Login, content: Boolean = false, readers: Boolean = false) {
        require(login.server.host in setOf("127.0.0.1","10.0.2.2") && login.user == "fixture")
        val profile = Profile(UUID.randomUUID().toString(),"测试共享",login.server,login.user)
        val book = Connections(context)
        val privateRoot = File(context.filesDir, "qa-" + UUID.randomUUID()).canonicalFile
        check(privateRoot.mkdir())
        val source = File(privateRoot, "原目录").apply { check(mkdir()) }
        val target = File(privateRoot, "新目录").apply { check(mkdir()) }
        app.privateVolume = privateRoot
        app.television = (content || readers) && (context.packageManager.hasSystemFeature("android.software.leanback") ||
            context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK ==
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION)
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
            if (content || readers) {
                val checks = ContentChecks(runner, screen, note, ::ui, ::waitFor, ::go, ::click, ::longPress)
                if (readers) checks.readers(profile, login, source)
                else checks.run(profile, login, source, target)
                return
            }
            exerciseFavorites(profile, login, source, bin)
            go(Place.Device(source))
            ctrl(KeyEvent.KEYCODE_A)
            check(tab.selected.size == 2)
            click(msg(R.string.copy))
            val network = Place.Share(profile.id, "scratch", "")
            go(network)
            click(msg(R.string.paste_count, 2))
            waitFor("multi-copy title") { hasDialogTitle(msg(R.string.copy_many_question, 2)) }
            click(msg(R.string.confirm_copy))
            waitComplete(0, true)
            check(bin.readBytes().contentEquals(data))
            go(network)
            check(tab.rows.size == 2)
            note("Ctrl+A, local to SMB multi-paste, confirmation, service and history passed")
            ctrl(KeyEvent.KEYCODE_A)
            ctrl(KeyEvent.KEYCODE_X)
            go(Place.Device(target))
            ctrl(KeyEvent.KEYCODE_V)
            waitFor("multi-move title") { hasDialogTitle(msg(R.string.move_many_question, 2)) }
            click(msg(R.string.confirm_move))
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
            click(msg(R.string.copy))
            go(Place.Device(target))
            click(msg(R.string.paste_count, 1))
            waitComplete(2, false)
            val hash = "ba5648f8a9fd25fc6f20d673ff8416fdeecd83cd41d538d3ba2299f4e7aed362"
            val file = File(target, "DuoShelf-sample.bin")
            check(file.length() == 24L * MIB + 137)
            check(history.entries().first().getString("hash") == hash)
            check(screen.active && screen.store.load() == null)
            go(Place.Transfers)
            waitFor("transfer center") { screen.frame.all().filterIsInstance<TextView>().any { it.text == msg(R.string.transfer_center) } }
            note("Long-press copy, single SMB fast paste and digest passed without setup page")
            exerciseRemoteDelete(profile, login)
            checkIncomingCopy(profile, login)
            exerciseExternalApps(runner, screen, profile, privateRoot, note)
            File(context.filesDir,"paste-report.txt").writeText("PASS")
        } finally {
            if (::screen.isInitialized) ui { screen.finish() }
            TransferService.current?.control?.stop(Stop.CANCEL)
            waitFor("stop QA service") { TransferService.current?.running != true }
            runner.waitForIdleSync()
            app.television = false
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
