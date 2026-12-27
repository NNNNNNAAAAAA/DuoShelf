package cn.k90.smb

import android.os.SystemClock
import android.text.Spanned
import android.text.style.ImageSpan
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

private fun ContentChecks.key(viewer: Screen, code: Int) {
    ui {
        viewer.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        viewer.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
    runner.waitForIdleSync()
}

private fun ContentChecks.tap(viewer: Screen, description: String) {
    ui {
        val target = viewer.frame.all().first { it.isShown && it.contentDescription == description }
        check(target.isEnabled && target.performClick())
    }
    runner.waitForIdleSync()
}

private fun ContentChecks.swipe(viewer: Screen) {
    ui {
        val w = viewer.window.decorView.width
        val h = viewer.window.decorView.height
        val now = SystemClock.uptimeMillis()
        for (i in 0..5) {
            val action = when (i) {
                0 -> MotionEvent.ACTION_DOWN
                5 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val e = MotionEvent.obtain(now, now + i * 30, action, w * (0.85f - i * .14f), h * .5f, 0)
            viewer.dispatchTouchEvent(e)
            e.recycle()
        }
    }
    runner.waitForIdleSync()
}

/** Recreate the actual viewer with a remote document open, as when changing a window size. */
private inline fun <reified T : Screen> ContentChecks.recreateReader(before: T): T {
    val watch = runner.addMonitor(T::class.java.name, null, false)
    try {
        ui { before.recreate() }
        val after = runner.waitForMonitorWithTimeout(watch, 15_000) as T
        check(after !== before)
        waitFor("reader recreation") { before.isDestroyed && after.active && after.hasWindowFocus() }
        return after
    } finally { runner.removeMonitor(watch) }
}

private fun ContentChecks.readPdf(name: String, local: Boolean, broken: Boolean = false) {
    val monitor = runner.addMonitor(PdfActivity::class.java.name, null, false)
    try {
        open(name)
        var pdf = runner.waitForMonitorWithTimeout(monitor, 12_000) as PdfActivity
        fun surface() = pdf.frame.all().filterIsInstance<PhotoSurface>().single()
        // Pages 1 and 3 have the same size and artwork. Only the time in the first
        // row on page 1 extends past x=52 in the fixture's 420 x 620 coordinates.
        fun hasMinutes(image: android.graphics.Bitmap): Boolean {
            for (y in image.height * 344 / 620 until image.height * 358 / 620)
                for (x in image.width * 52 / 420 until image.width * 70 / 420)
                    if (android.graphics.Color.red(image.getPixel(x, y)) < 180) return true
            return false
        }
        fun page(number: Int) = waitFor("PDF page $number") {
            if (has("暂时无法预览")) error("PDF: " + pdf.frame.all().filterIsInstance<TextView>()
                .filter { it.isShown }.joinToString("/") { it.text })
            val image = surface().photo?.image
            pdf.active && pdf.hasWindowFocus() && has("$number / 3") && image != null &&
                (image.width > image.height) == (number == 2) &&
                (number == 2 || hasMinutes(image) == (number == 1)) &&
                image.getPixel(image.width / 2, (image.height * .36f).toInt()) != android.graphics.Color.WHITE
        }
        try {
            if (broken) {
                waitFor("invalid PDF fallback") { has("暂时无法预览") && has("用其他应用打开") }
                check(surface().photo == null)
                note("Broken PDF kept the file manager running with retry and external choice")
                return
            }
            page(1)
            if (screen.tv) waitFor("TV PDF focus") { surface().isFocused }
            if (local) {
                capture("pdf")
                if (screen.tv) key(pdf, KeyEvent.KEYCODE_DPAD_RIGHT) else swipe(pdf)
                page(2)
                if (screen.tv) {
                    key(pdf, KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor("TV zoom and sharp detail") { surface().zoom > 1f && pdf.showingDetail }
                    capture("pdf-zoom")
                    key(pdf, KeyEvent.KEYCODE_DPAD_RIGHT)
                    ui { check(has("2 / 3")) }
                    key(pdf, KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor("TV fit") { surface().zoom == 1f }
                    key(pdf, KeyEvent.KEYCODE_DPAD_DOWN)
                    waitFor("TV jump shortcut") { pdf.frame.findFocus()?.contentDescription == "跳页" }
                    key(pdf, KeyEvent.KEYCODE_DPAD_UP)
                    waitFor("TV jump return") { surface().hasFocus() }
                } else {
                    tap(pdf, "放大")
                    waitFor("phone zoom and sharp detail") { surface().zoom > 1f && pdf.showingDetail }
                    capture("pdf-zoom")
                    tap(pdf, "适合整页")
                    waitFor("phone fit") { surface().zoom == 1f }
                }
                tap(pdf, "跳页")
                edit("页码", "4")
                click("跳转")
                waitFor("range warning") { has("跳至指定页") }
                edit("页码", "3")
                click("跳转")
                page(3)
                ui { check(!pdf.frame.all().first { it.contentDescription == "下一页" }.isEnabled) }
                tap(pdf, "上一页")
                page(2)
            } else {
                tap(pdf, "下一页")
                page(2)
                pdf = recreateReader(pdf)
                page(2)
                // Immediately consecutive commands must leave the last requested page on screen.
                ui {
                    fun press(label: String) {
                        val button = pdf.frame.all().single { it.contentDescription == label }
                        check(button.isEnabled && button.performClick())
                    }
                    press("下一页")
                    press("上一页")
                    press("上一页")
                }
                page(1)
                note("SMB PDF kept page 2 after recreation, rapid 3-2-1 sequence returned page 1")
            }
            note((if (local) "Local" else "SMB") + " isolated PDF renderer: portrait and landscape, displayed pixels, page navigation verified")
        } finally {
            ui { pdf.finish() }
            waitFor("back from PDF") { screen.active && pdf.isDestroyed && !tab.loading }
        }
    } finally { runner.removeMonitor(monitor) }
}

private fun ContentChecks.readEpub(name: String, local: Boolean) {
    val monitor = runner.addMonitor(DocumentActivity::class.java.name, null, false)
    try {
        open(name)
        var doc = runner.waitForMonitorWithTimeout(monitor, 12_000) as DocumentActivity
        try {
            fun chapterOne() = waitFor("EPUB content, metadata, inline art") {
                if (has("暂时无法预览")) error("EPUB: " + doc.frame.all().filterIsInstance<TextView>()
                    .filter { it.isShown }.joinToString("/") { it.text })
                doc.active && doc.hasWindowFocus() && has("湖边散记") && has("只白鹭") &&
                    doc.frame.all().filterIsInstance<TextView>().any {
                        val span = it.text as? Spanned
                        span?.getSpans(0,span.length,ImageSpan::class.java)?.size == 1
                    }
            }
            chapterOne()
            if (screen.tv) waitFor("EPUB TV body") { doc.frame.findFocus() is ScrollView }
            if (local) capture("epub")
            if (screen.tv) key(doc, KeyEvent.KEYCODE_DPAD_RIGHT) else swipe(doc)
            waitFor("next chapter") { has("阵雨停了") && has("2 / 2") }
            if (local) {
                if (screen.tv) {
                    key(doc, KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor("TV chapters shortcut") { (doc.frame.findFocus() as? TextView)?.text == "目录" }
                }
                click("目录")
                waitFor("EPUB TOC") { has("章节目录") && has("湖岸晨光") && has("雨后的栈道") }
                capture("chapters")
                edit("筛选章节", "晨光")
                waitFor("filtered TOC") { windows().filterIsInstance<ListView>().any { it.isShown && it.count == 1 } }
                ui {
                    val list = windows().filterIsInstance<ListView>().first { it.isShown && it.count == 1 }
                    check(list.performItemClick(list.getChildAt(0),0,0))
                }
                chapterOne()
                tap(doc, "放大字号")
                chapterOne()
                tap(doc, "查找文字")
                edit("查找文字", "木栈道")
                click("查找下一处")
                waitFor("reader search result") {
                    doc.frame.all().filterIsInstance<TextView>().any {
                        val text = it.text as? Spanned
                        text?.getSpans(0,text.length,android.text.style.BackgroundColorSpan::class.java)?.size == 1
                    }
                }
            } else {
                doc = recreateReader(doc)
                waitFor("EPUB chapter retained") { has("阵雨停了") && has("2 / 2") }
                tap(doc, "上一页")
                chapterOne()
                note("SMB EPUB kept chapter 2 after recreation and returned to illustrated chapter 1")
            }
            note((if (local) "Local" else "SMB") + " EPUB: spine order, metadata, paragraphs, inline art and chapters passed")
        } finally {
            ui { doc.finish() }
            waitFor("back from EPUB") { screen.active && doc.isDestroyed && !tab.loading }
        }
    } finally { runner.removeMonitor(monitor) }
}

internal fun ContentChecks.readers(profile: Profile, login: Login, source: File) {
    require(context.packageName == "cn.k90.smb.qa" && login.server.host in setOf("10.0.2.2", "127.0.0.1"))
    val docs = File(source, "图书").apply { check(mkdir()) }
    val pdf = File(docs, "湖岸手册.PDF").apply { writeBytes(ReaderFixtures.pdf()) }
    val epub = File(docs, "湖边散记.ePub").apply { writeBytes(ReaderFixtures.epub()) }
    val broken = File(docs, "不完整.pdf").apply { writeText("not a document") }
    val original = epub.readBytes()
    go(Place.Device(docs))
    readPdf(pdf.name, true)
    readEpub(epub.name, true)
    readPdf(broken.name, true, broken = true)
    check(epub.readBytes().contentEquals(original))
    remoteTree(login, "scratch").use { tree ->
        for (file in listOf(pdf, epub)) tree.write("/" + file.name, file.length(), {}) { it.write(file.readBytes()) }
    }
    go(Place.Share(profile.id, "scratch", ""))
    readPdf(pdf.name, false)
    readEpub(epub.name, false)
    waitFor("document caches removed") { context.cacheDir.list().orEmpty().none { it.startsWith("document-") } }
    EpubBook.open(PreparedDocument(epub, epub.directoryEntry().item)) { true }.use { book ->
        epub.appendText("changed")
        check(runCatching { book.chapter(0) { true } }.exceptionOrNull() is LocalFailure)
    }
    check(epub.exists())
    note("PDF zoom, jump range, EPUB chapter filter, font and search, modified source and private cache cleanup passed")
}
