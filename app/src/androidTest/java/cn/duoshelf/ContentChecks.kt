package cn.duoshelf

import android.app.Instrumentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** No device files or saved accounts: only the QA private volume and authenticated RAM fixture. */
internal class ContentChecks(
    val runner: Instrumentation,
    val screen: MainActivity,
    val note: (String) -> Unit,
    val ui: (() -> Unit) -> Unit,
    val waitFor: (String, () -> Boolean) -> Unit,
    val go: (Place) -> Unit,
    val click: (String) -> Unit,
    private val longPress: (String) -> Unit
) {
    val context = runner.targetContext
    val tab get() = screen.workspace.current

    fun View.all(): Sequence<View> = sequence {
        yield(this@all)
        if (this@all is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).all())
    }
    fun windows() = WindowInspector.getGlobalWindowViews().asSequence().filter { it.isShown }.flatMap { it.all() }
    fun has(value: String) = windows().filterIsInstance<TextView>().any { it.isShown && value in it.text.toString() }

    fun capture(name: String) {
        runner.waitForIdleSync()
        SystemClock.sleep(240)
        lateinit var b: Bitmap
        ui {
            val root = WindowInspector.getGlobalWindowViews().last { it.isShown && it.width > 0 && it.height > 0 }
            val scale = minOf(1f, 800f / root.width, 1200f / root.height)
            b = Bitmap.createBitmap((root.width * scale).toInt(), (root.height * scale).toInt(), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(b)
            canvas.scale(scale, scale)
            root.draw(canvas)
        }
        File(context.filesDir, "content-$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        b.recycle()
    }

    fun open(name: String, refreshFavorites: Boolean = false) {
        ui {
            val list = screen.frame.all().filterIsInstance<GridView>().single()
            val index = (0 until list.count).single { (list.getItemAtPosition(it) as Entry).item.name == name }
            check(list.performItemClick(list.getChildAt(index - list.firstVisiblePosition), index, index.toLong()))
            if (refreshFavorites) {
                // Force the refresh before the callback can run, independent of emulator speed.
                check(tab.at == Place.Favorites)
                screen.syncFavorites()
            }
        }
        runner.waitForIdleSync()
    }

    fun edit(description: String, value: String) {
        waitFor("field $description") {
            val field = windows().filterIsInstance<EditText>().firstOrNull { it.contentDescription == description }
            if (field != null) field.setText(value)
            field != null
        }
    }

    private fun runArchive(action: Int, operation: Int) {
        // Preparing an archive happens asynchronously. A previous result can still be visible.
        val before = TransferService.current
        val verb = msg(operation)
        click(msg(action))
        waitFor("new archive job ($verb)") {
            TransferService.current?.let { it !== before && !it.running } == true
        }
        val job = requireNotNull(TransferService.current)
        val p = job.view()
        check(p.phase == Phase.COMPLETE) { p.phase.toString() + " " + p.info }
        check(job.request is ArchiveRequest && job.request.operation == verb) {
            "Expected $verb, got " + (job.request as? BatchRequest)?.operation + " (" + job.request.javaClass.simpleName + ")"
        }
        waitFor("archive history") { History(context).entries().firstOrNull()?.operationLabel() == verb }
        click(msg(R.string.back_to_files))
        waitFor("archive return") { screen.active && !tab.loading }
    }

    private fun containers(source: File, target: File, testKey: String): File {
        val output = File(source, "压缩结果").apply { check(mkdir()) }
        val other = File(source, "相册").apply { check(mkdir()) }
        File(other, "图.txt").writeText("另一张")
        check(File(other, "留空").mkdir())
        val loose = File(source, "多选 + 文件.bin")
        go(Place.Device(source))
        longPress("图片")
        click(msg(R.string.multi_select))
        open("相册")
        open(loose.name)
        check(tab.choosing && tab.selected.size == 3 && tab.selected.count { it.item.folder } == 2)
        capture("mixed")
        if (screen.tv) {
            fun press(code: Int) {
                ui {
                    screen.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                    screen.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                }
                runner.waitForIdleSync()
            }
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            waitFor("TV selection drawer") { screen.tvDrawer != null && screen.frame.findFocus()?.contentDescription == msg(R.string.copy) }
            repeat(2) { press(KeyEvent.KEYCODE_DPAD_UP) }
            waitFor("TV compression") { screen.frame.findFocus()?.contentDescription == msg(R.string.compress) }
            capture("tv-pack")
            press(KeyEvent.KEYCODE_DPAD_CENTER)
        } else click(msg(R.string.compress))
        edit(msg(R.string.archive_name), "出行")
        waitFor("empty password hint") { has(msg(R.string.archive_no_password)) }
        waitFor("summary counts") {
            has(msg(R.string.compress_many, 3)) &&
                has(msg(R.string.folder_count, 2) + " · " + msg(R.string.file_count, 1))
        }
        capture("pack")
        click(msg(R.string.review_selection))
        waitFor("summary items") { has("图片/") && has("相册/") && has(loose.name) }
        ui {
            val window = WindowInspector.getGlobalWindowViews().last { it.all().filterIsInstance<TextView>().any { t -> t.text == msg(R.string.archive_selection) } }
            check(window.all().first { it.contentDescription == msg(R.string.close) }.performClick())
        }
        edit(msg(R.string.archive_password), testKey)
        waitFor("encryption hint") { has(msg(R.string.archive_zip_aes)) }
        click("TAR")
        waitFor("loss of encryption warning") { has(msg(R.string.switch_plain)) }
        click(msg(R.string.cancel))
        waitFor("ZIP and password retained") {
            has(".zip") && windows().filterIsInstance<EditText>().any { it.contentDescription == msg(R.string.archive_password) && it.text.toString() == testKey }
        }
        click(msg(R.string.choose_location))
        click(msg(R.string.browse_local))
        waitFor("choose output subfolder") {
            val list = windows().filterIsInstance<android.widget.ListView>().lastOrNull()
            val index = list?.let { l -> (0 until l.count).firstOrNull { l.getItemAtPosition(it) == output } }
            list != null && index != null && list.performItemClick(list.getChildAt(index - list.firstVisiblePosition), index, index.toLong())
        }
        waitFor("empty target") { has(msg(R.string.no_subfolders)) }
        click(msg(R.string.save_here))
        waitFor("saved archive form") {
            windows().filterIsInstance<EditText>().any { it.contentDescription == msg(R.string.archive_password) && it.text.toString() == testKey }
        }
        runArchive(R.string.start_compress, R.string.compress)
        check(File(output, "出行.zip").isFile)
        go(Place.Device(output))
        open("出行.zip")
        edit(msg(R.string.extract_folder), "展开")
        capture("extract")
        edit(msg(R.string.archive_password), testKey)
        click(msg(R.string.list_archive))
        waitFor("contents") { has("图片/图.txt") }
        ui {
            val close = WindowInspector.getGlobalWindowViews().last { it.all().filterIsInstance<TextView>().any { t -> t.text == msg(R.string.archive_contents) } }
            check(close.all().first { it.contentDescription == msg(R.string.close) }.performClick())
        }
        runArchive(R.string.start_extract, R.string.extract)
        check(File(output, "展开/图片/图.txt").readText() == "双栖文件")
        check(File(output, "展开/相册/图.txt").readText() == "另一张")
        check(File(output, "展开/相册/留空").isDirectory)
        check(File(output, "展开/" + loose.name).readBytes().contentEquals(loose.readBytes()))
        note("Mixed " + (if (screen.tv) "TV" else "phone") + " selection: two directories plus one file, output picker, same child names, empty directory, AES ZIP, list, extract and history passed")
        for (format in listOf(ArchiveFormat.SEVEN, ArchiveFormat.TAR_GZ, ArchiveFormat.TAR)) {
            val pick = File(source, "图片")
            val clip = FileClip(Storage(), listOf(Picked(pick.portablePath, pick.entry().item)), false)
            val key = if (format.password) testKey else ""
            val packed = File(target, "样本" + format.suffix)
            ArchiveRequest(clip, target.portablePath, screen.files, null, context.cacheDir,
                format, false, packed.name, key.toCharArray()).use { it.run(Control(), Meter(it.plan)) }
            val output = File(target, format.name).apply { check(mkdir()) }
            ArchiveReader(packed, format, key.toCharArray(), false, Control()).read(output)
            check(File(output, "图片/图.txt").readText() == "双栖文件")
            note("Android archive read/write " + format.label + " passed")
        }
        for (version in 4..5) {
            val name = "rar" + version + "-encrypted-headers.rar"
            val file = File(target, name)
            runner.context.assets.open("rar/" + name).use { input -> file.outputStream().use { input.copyTo(it) } }
            val folder = File(target, "RAR" + version).apply { check(mkdir()) }
            // Arcana's public synthetic passphrase for these two fixtures only.
            val result = ArchiveReader(file, ArchiveFormat.RAR, "secret".toCharArray(), false, Control()).read(folder)
            check(result.size == 35111L)
            check(sha256().digest(File(folder, "bin/random.bin").readBytes()).hex() ==
                "8fe774a9e65a6c63fc7df534a66e2bafb44a73813a37b2abcc178749b237552e")
            note("Android RAR" + version + " encrypted headers and SHA-256 passed")
        }
        return File(output, "出行.zip")
    }

    private fun xml(vararg parts: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((path, text) in parts) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** Also exercise Android's emulated storage filesystem, not just internal app storage. */
    private fun externalVolume() {
        if (android.os.Build.HARDWARE !in listOf("ranchu", "goldfish")) return
        val base = checkNotNull(context.getExternalFilesDir(null)).canonicalFile
        check(base.path.endsWith("/Android/data/cn.duoshelf.qa/files"))
        val root = java.nio.file.Files.createTempDirectory(base.toPath(), "qa-zip-").toFile()
        try {
            val files = LocalFiles(listOf(Volume("qa", root)))
            val album = File(root, "照片").apply { check(mkdir()) }
            File(album, "同名.txt").writeText("在目录中")
            val loose = File(root, "同名.txt").apply { writeText("单独选中") }
            val old = File(root, "出行.zip").apply { writeText("旧文件") }
            fun execute(items: List<File>, extract: Boolean, out: String): File {
                val clip = FileClip(Storage(), items.map { Picked(it.portablePath, it.directoryEntry().item) }, false)
                ArchiveRequest(clip, root.portablePath, files, null, context.cacheDir, ArchiveFormat.ZIP,
                    extract, out, charArrayOf()).use { request ->
                    val meter = Meter(request.plan)
                    request.run(Control(), meter)
                    val view = meter.view()
                    check(view.phase == Phase.COMPLETE)
                    return File(root, view.filename)
                }
            }
            val archive = execute(listOf(album, loose), false, old.name)
            check(archive.name == "出行 (1).zip" && old.readText() == "旧文件")
            val result = execute(listOf(archive), true, album.name)
            check(result.name == "照片 (1)" && result.isDirectory)
            check(File(result, "照片/同名.txt").readText() == "在目录中")
            check(File(result, "同名.txt").readText() == "单独选中")
            check(root.list().orEmpty().none { it.startsWith(".duoshelf-stage-") })
            note("Emulated external app volume: mixed ZIP, file/folder conflicts, original and nested names passed")
        } finally {
            check(root.parentFile == base && root.name.startsWith("qa-zip-") && root.canonicalFile == root)
            check(root.deleteRecursively())
        }
    }

    private fun preview(name: String, expected: String, shot: String) {
        val monitor = runner.addMonitor(DocumentActivity::class.java.name, null, false)
        try {
            open(name)
            val doc = runner.waitForMonitorWithTimeout(monitor, 8000) as DocumentActivity
            waitFor(name) { doc.active && has(expected) }
            fun readingFocus(): Boolean = if (shot == "sheet") {
                doc.frame.findFocus() is android.widget.HorizontalScrollView
            } else doc.frame.findFocus() is android.widget.ScrollView
            if (screen.tv) waitFor("TV reading focus on " + name) { doc.hasWindowFocus() && readingFocus() }
            capture(shot)
            if (shot == "long") {
                fun key(code: Int) = ui {
                    doc.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                    doc.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                }
                waitFor("first screen of text") { has("周末出行记录") && !has("第二页结束") }
                if (screen.tv) {
                    ui { check(readingFocus()) }
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                } else ui { check(doc.frame.all().first { it.contentDescription == msg(R.string.next_page) }.performClick()) }
                waitFor("next screen within the same part") { !has("周末出行记录") && has("沿湖边步行") }
                if (screen.tv) {
                    key(KeyEvent.KEYCODE_DPAD_LEFT)
                    waitFor("document previous") { has("周末出行记录") }
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor("TV reader shortcuts") { (doc.frame.findFocus() as? TextView)?.text == msg(R.string.contents) }
                    key(KeyEvent.KEYCODE_DPAD_UP)
                    waitFor("TV return to reading") { readingFocus() }
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    waitFor("TV reader after returning from tools") { readingFocus() && !has("周末出行记录") }
                    note("TV document focus, previous/next and quick tools passed")
                }
                ui { check(doc.frame.all().first { it.contentDescription == msg(R.string.find_text) }.performClick()) }
                edit(msg(R.string.find_text), "第二页结束")
                click(msg(R.string.find_next))
                waitFor("text search reaches final part") { has("第二页结束") && doc.hasWindowFocus() }
            }
            ui {
                check(doc.frame.all().first { it.contentDescription == msg(R.string.font_larger) }.performClick())
                doc.finish()
            }
            waitFor("return to list") { screen.active && doc.isDestroyed && !tab.loading }
        } finally { runner.removeMonitor(monitor) }
    }

    fun run(profile: Profile, login: Login, source: File, target: File) {
        check(context.packageName == "cn.duoshelf.qa" && login.server.host in setOf("10.0.2.2", "127.0.0.1"))
        val testKey = "测试" + UUID.randomUUID().toString().take(6)
        val localZip = containers(source, target, testKey)
        externalVolume()
        val docs = File(source, "资料").apply { check(mkdir()) }
        File(docs, "行程安排.xlsx").writeBytes(xml(
            "xl/workbook.xml" to """<workbook xmlns:r="urn:doc/relationships"><sheets>
                <sheet name="周末行程" r:id="main"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="main" Target="worksheets/sheet1.xml"/></Relationships>""",
            "xl/sharedStrings.xml" to "<sst><si><t>天文馆</t></si></sst>",
            "xl/worksheets/sheet1.xml" to """<worksheet><sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>时间</t></is></c><c r="B1" t="inlineStr"><is><t>地点</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>10:00</t></is></c><c r="B2" t="s"><v>0</v></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>15:00</t></is></c><c r="B3" t="inlineStr"><is><t>博物馆</t></is></c></row>
                </sheetData></worksheet>"""))
        File(docs, "旅行分享.pptx").writeBytes(xml(
            "ppt/presentation.xml" to """<presentation xmlns:r="urn:doc/relationships"><sldId id="7" r:id="p"/></presentation>""",
            "ppt/_rels/presentation.xml.rels" to """<Relationships><Relationship Id="p" Target="slides/slide2.xml"/></Relationships>""",
            "ppt/slides/slide2.xml" to "<p><t>我们的旅行记录</t></p>"))
        File(docs, "旅途记录.txt").writeText("周末出行记录\n" + "下一站沿湖边步行，经过山脚的小路到达车站。\n".repeat(420) + "第二页结束")
        go(Place.Device(docs))
        preview("旅途记录.txt", "周末出行记录", "long")
        preview("行程安排.xlsx", "天文馆", "sheet")
        preview("旅行分享.pptx", "我们的旅行记录", "slides")
        val settings = context.getSharedPreferences("manager", Context.MODE_PRIVATE)
        val before = settings.getString("remoteImages", null)
        settings.edit().putString("remoteImages", "always").apply()
        try {
            val photo = ByteArrayOutputStream().also {
                val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.rgb(38, 156, 128))
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                bitmap.recycle()
            }.toByteArray()
            remoteTree(login, "scratch").use { tree ->
                fun write(name: String, data: ByteArray) = tree.write("/" + name, data.size.toLong(), {}) { it.write(data) }
                write("风景.png", photo)
                write("资料.docx", xml("word/document.xml" to
                    "<document><body><p><t>周末计划</t></p><p><t>早晨九点在车站见。</t></p></body></document>"))
                write("准备清单.txt", ("旅行准备清单\r\n\r\n1. 相机和电池\r\n2. 车票\r\n3. 移动电源\r\n4. 雨伞\r\n").toByteArray(Charset.forName("GBK")))
                write("共享.zip", localZip.readBytes())
                for (dir in listOf("远程甲", "远程乙")) {
                    tree.mkdir("/" + dir)
                    write(dir + "/同名.txt", dir.toByteArray())
                }
            }
            go(Place.Share(profile.id, "scratch", ""))
            waitFor("remote image thumbnail") {
                screen.frame.all().filterIsInstance<ImageView>().any { it.tag is RemoteThumbnail && it.drawable != null }
            }
            capture("remote")
            preview("准备清单.txt", "旅行准备清单", "text")
            preview("资料.docx", "早晨九点", "word")
            val picks = tab.rows.filter { it.item.name in listOf("准备清单.txt", "远程甲", "远程乙") }
            check(picks.size == 3)
            val clip = FileClip(Storage(profile, "scratch"), picks.map { Picked("/" + it.item.name, it.item) }, false)
            val packed = File(target, "远程.zip")
            ArchiveRequest(clip, target.portablePath, screen.files, login.duplicate(), context.cacheDir,
                ArchiveFormat.ZIP, false, packed.name, charArrayOf()).use { it.run(Control(), Meter(it.plan)) }
            check(packed.isFile)
            val remoteOut = File(target, "还原").apply { check(mkdir()) }
            ArchiveReader(packed, ArchiveFormat.ZIP, charArrayOf(), false, Control()).read(remoteOut)
            for (dir in listOf("远程甲", "远程乙")) check(File(remoteOut, dir + "/同名.txt").readText() == dir)
            check(File(remoteOut, "准备清单.txt").isFile)
            val zip = tab.rows.first { it.item.name == "共享.zip" }
            val remoteClip = FileClip(clip.source, listOf(Picked("/共享.zip", zip.item)), false)
            ArchiveRequest(remoteClip, target.portablePath, screen.files, login.duplicate(), context.cacheDir,
                ArchiveFormat.ZIP, true, "展开远程", charArrayOf()).use {
                val list = it.list(Control())
                check(list.locked && "图片/图.txt" in list.names)
            }
            ArchiveRequest(remoteClip, target.portablePath, screen.files, login.duplicate(), context.cacheDir,
                ArchiveFormat.ZIP, true, "展开远程", testKey.toCharArray()).use { it.run(Control(), Meter(it.plan)) }
            check(File(target, "展开远程/图片/图.txt").readText() == "双栖文件")
            check(File(target, "展开远程/相册/图.txt").readText() == "另一张")
            note("SMB: mixed ZIP with two directories, same child names, a file and encrypted remote extraction passed")
            waitFor("temporary previews and archives released") {
                context.cacheDir.list().orEmpty().none { it.startsWith("document-") || it.startsWith("archive-") }
            }
            note("Android XLSX/PPTX, SMB image thumbnail, GBK text, DOCX, encrypted ZIP listing and SMB packing passed")
        } finally {
            settings.edit().putString("remoteImages", before).apply()
            RemoteThumbnail.clear()
        }
    }
}
