package cn.k90.smb

import android.os.SystemClock
import android.text.Spanned
import android.text.style.ImageSpan
import android.text.style.ForegroundColorSpan
import android.text.style.BackgroundColorSpan
import android.view.KeyEvent
import android.view.MotionEvent
import android.webkit.WebView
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
            if (has(msg(R.string.preview_unavailable))) error("PDF: " + pdf.frame.all().filterIsInstance<TextView>()
                .filter { it.isShown }.joinToString("/") { it.text })
            val image = surface().photo?.image
            pdf.active && pdf.hasWindowFocus() && has("$number / 3") && image != null &&
                (image.width > image.height) == (number == 2) &&
                (number == 2 || hasMinutes(image) == (number == 1)) &&
                image.getPixel(image.width / 2, (image.height * .36f).toInt()) != android.graphics.Color.WHITE
        }
        try {
            if (broken) {
                waitFor("invalid PDF fallback") { has(msg(R.string.preview_unavailable)) && has(msg(R.string.open_in_app)) }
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
                    waitFor("TV jump shortcut") { pdf.frame.findFocus()?.contentDescription == msg(R.string.go_to_page) }
                    key(pdf, KeyEvent.KEYCODE_DPAD_UP)
                    waitFor("TV jump return") { surface().hasFocus() }
                } else {
                    tap(pdf, msg(R.string.zoom_in))
                    waitFor("phone zoom and sharp detail") { surface().zoom > 1f && pdf.showingDetail }
                    capture("pdf-zoom")
                    tap(pdf, msg(R.string.fit_page))
                    waitFor("phone fit") { surface().zoom == 1f }
                }
                tap(pdf, msg(R.string.go_to_page))
                edit(msg(R.string.page_number), "4")
                click(msg(R.string.go))
                waitFor("range warning") { has(msg(R.string.jump_to_page)) }
                edit(msg(R.string.page_number), "3")
                click(msg(R.string.go))
                page(3)
                ui { check(!pdf.frame.all().first { it.contentDescription == msg(R.string.next_page) }.isEnabled) }
                tap(pdf, msg(R.string.previous_page))
                page(2)
            } else {
                tap(pdf, msg(R.string.next_page))
                page(2)
                pdf = recreateReader(pdf)
                page(2)
                // Immediately consecutive commands must leave the last requested page on screen.
                ui {
                    fun press(label: String) {
                        val button = pdf.frame.all().single { it.contentDescription == label }
                        check(button.isEnabled && button.performClick())
                    }
                    press(msg(R.string.next_page))
                    press(msg(R.string.previous_page))
                    press(msg(R.string.previous_page))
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

private fun ContentChecks.readBook(name: String, local: Boolean) {
    val kind = requireNotNull(ebookKind(name))
    val monitor = runner.addMonitor(DocumentActivity::class.java.name, null, false)
    try {
        open(name)
        var doc = runner.waitForMonitorWithTimeout(monitor, 12_000) as DocumentActivity
        try {
            fun chapterTwo() = has("阵雨停了") && has(doc.getString(
                if (doc.tv && doc.wide) R.string.chapter_tv else R.string.document_pages, 2, 2))
            fun chapterOne() = waitFor("$kind content, metadata, inline art") {
                if (has(msg(R.string.preview_unavailable))) error("$kind: " + doc.frame.all().filterIsInstance<TextView>()
                    .filter { it.isShown }.joinToString("/") { it.text })
                doc.active && doc.hasWindowFocus() && has("湖边散记") && has("只白鹭") &&
                    doc.frame.all().filterIsInstance<TextView>().any {
                        val span = it.text as? Spanned
                        span?.getSpans(0,span.length,ImageSpan::class.java)?.size == 1
                    }
            }
            chapterOne()
            if (screen.tv) waitFor("$kind TV body") { doc.frame.findFocus() is ScrollView }
            if (local) capture(kind.lowercase())
            if (screen.tv) key(doc, KeyEvent.KEYCODE_DPAD_RIGHT) else swipe(doc)
            waitFor("next chapter") { chapterTwo() }
            if (local) {
                if (screen.tv) {
                    key(doc, KeyEvent.KEYCODE_DPAD_CENTER)
                    waitFor("TV chapters shortcut") { (doc.frame.findFocus() as? TextView)?.text == msg(R.string.contents) }
                }
                click(msg(R.string.contents))
                waitFor("$kind TOC") { has(msg(R.string.chapter_list)) && has("湖岸晨光") && has("雨后的栈道") }
                if (kind == "EPUB") capture("chapters")
                edit(msg(R.string.filter_chapters), "晨光")
                waitFor("filtered TOC") { windows().filterIsInstance<ListView>().any { it.isShown && it.count == 1 } }
                ui {
                    val list = windows().filterIsInstance<ListView>().first { it.isShown && it.count == 1 }
                    check(list.performItemClick(list.getChildAt(0),0,0))
                }
                chapterOne()
                tap(doc, msg(R.string.font_larger))
                chapterOne()
                tap(doc, msg(R.string.find_text))
                edit(msg(R.string.find_text), "木栈道")
                click(msg(R.string.find_next))
                waitFor("reader search result") {
                    doc.frame.all().filterIsInstance<TextView>().any {
                        val text = it.text as? Spanned
                        text?.getSpans(0,text.length,android.text.style.BackgroundColorSpan::class.java)?.size == 1
                    }
                }
            } else {
                doc = recreateReader(doc)
                waitFor("$kind chapter retained") { chapterTwo() }
                tap(doc, msg(R.string.previous_page))
                chapterOne()
                note("SMB $kind kept chapter 2 after recreation and returned to illustrated chapter 1")
            }
            note((if (local) "Local" else "SMB") + " $kind: reading order, metadata, paragraphs, inline art and chapters passed")
        } finally {
            ui { doc.finish() }
            waitFor("back from $kind") { screen.active && doc.isDestroyed && !tab.loading }
        }
    } finally { runner.removeMonitor(monitor) }
}

private fun ContentChecks.checkDocument(name: String, inspect: (DocumentActivity) -> Unit) {
    val monitor = runner.addMonitor(DocumentActivity::class.java.name, null, false)
    try {
        open(name)
        val doc = runner.waitForMonitorWithTimeout(monitor, 12_000) as DocumentActivity
        try { inspect(doc) } finally {
            ui { doc.finish() }
            waitFor("back from $name") { screen.active && doc.isDestroyed && !tab.loading }
        }
    } finally { runner.removeMonitor(monitor) }
}

private fun ContentChecks.protectedBook(name: String) = checkDocument(name) {
    waitFor("protected book refused") {
        has(msg(R.string.ebook_encrypted)) && has(msg(R.string.open_in_app)) && !has("白鹭")
    }
    note("Protected book offers another app without showing the body")
}

private fun ContentChecks.readCode(name: String, local: Boolean) = checkDocument(name) { doc ->
    fun code() = doc.frame.all().filterIsInstance<TextView>().singleOrNull {
        it.isShown && it.text.toString() == ReaderFixtures.code
    }?.text as? Spanned
    fun colors() = code()?.let {
        it.getSpans(0, it.length, ForegroundColorSpan::class.java).map { span -> span.foregroundColor }.toSet().size
    } ?: 0
    fun found() = code()?.let {
        val span = it.getSpans(0, it.length, BackgroundColorSpan::class.java).singleOrNull()
        span != null && it.subSequence(it.getSpanStart(span), it.getSpanEnd(span)).toString() == "青海湖"
    } == true
    waitFor("source and syntax colors") { doc.active && doc.hasWindowFocus() && has("Kotlin") && colors() >= 5 }
    if (screen.tv) waitFor("TV code focus") { doc.frame.findFocus() is ScrollView }
    if (local) capture("code")
    tap(doc, msg(R.string.find_text))
    edit(msg(R.string.find_text), "青海湖")
    click(msg(R.string.find_next))
    waitFor("syntax plus search") { colors() >= 5 && found() }
    click(msg(R.string.encoding))
    click(msg(R.string.syntax_colors))
    waitFor("search with colors off") { colors() == 0 && found() }
    click(msg(R.string.encoding))
    click(msg(R.string.syntax_colors))
    waitFor("recolor") { colors() >= 5 && found() }
    note((if (local) "Local" else "SMB") + " source preserved, colors toggled and search retained")
}

private fun ContentChecks.folderSort(first: Place.Device, second: Place.Device, share: Place.Share) {
    val preferences = SortPreferences(screen.settings)
    val places = listOf(first, second, share)
    val original = places.associateWith(preferences::read)
    fun choose(order: Order) {
        ui { screen.folderOptions(tab) }
        click(msg(R.string.sort_by))
        click(order.title)
        waitFor("persisted sorting") { tab.order == order && preferences.read(tab.at) == tab.sorting }
    }
    try {
        for (place in places) preferences.write(place, SortChoice(Order.NAME))
        go(second)
        go(first)
        choose(Order.SIZE)
        choose(Order.SIZE)
        go(second)
        ui { check(tab.sorting == SortChoice(Order.NAME)) }
        choose(Order.EXT)
        go(share)
        ui { check(tab.sorting == SortChoice(Order.NAME)) }
        choose(Order.MODIFIED)
        for ((place, expected) in places.zip(listOf(SortChoice(Order.SIZE, true), SortChoice(Order.EXT),
            SortChoice(Order.MODIFIED)))) {
            go(place)
            ui {
                check(tab.sorting == expected)
                check(SortPreferences(screen.settings).read(place) == expected)
            }
        }
        note("Independent sort menu and preferences passed for two local folders and an SMB share")
    } finally { original.forEach { (place, choice) -> preferences.write(place, choice) } }
}

private fun ContentChecks.readHtml(file: File, local: Boolean) {
    val prefix = if (local) "Local" else "SMB"
    val monitor = runner.addMonitor(DocumentActivity::class.java.name, null, false)
    try {
        open(file.name)
        var doc = runner.waitForMonitorWithTimeout(monitor, 15_000) as DocumentActivity
        fun web() = doc.frame.all().filterIsInstance<WebView>().singleOrNull { it.isShown }
        fun code() = doc.frame.all().filterIsInstance<TextView>().singleOrNull {
            it.isShown && it.text.startsWith("<!doctype html>") && it.text.contains("DuoShelf-HTML-111")
        }?.text as? Spanned
        fun source() = waitFor("highlighted HTML source") {
            val text = code()
            text != null && !text.contains("Content-Security-Policy") && web() == null &&
                text.getSpans(0, text.length, ForegroundColorSpan::class.java).size >= 10 &&
                (!screen.tv || doc.frame.findFocus() is ScrollView)
        }
        fun page() = waitFor("static HTML loaded") {
            web()?.let { view ->
                view.progress == 100 && view.title == "DuoShelf-HTML-111" && view.contentHeight > 0 &&
                    doc.active && doc.hasWindowFocus() && (!screen.tv || view.hasFocus())
            } == true
        }
        fun select(id: Int) {
            if (screen.tv) {
                key(doc, KeyEvent.KEYCODE_DPAD_CENTER)
                waitFor("TV switch focus") { (doc.frame.findFocus() as? TextView)?.text == msg(id) }
                key(doc, KeyEvent.KEYCODE_DPAD_CENTER)
            } else click(msg(id))
        }
        try {
            waitFor("HTML response") { doc.active && has(msg(R.string.html_offline)) && (web() != null || code() != null) }
            if (WebView.getCurrentWebViewPackage() == null) {
                source()
                note("$prefix HTML source fallback passed without a system WebView")
                return
            }
            page()
            ui {
                with(web()!!.settings) {
                    check(!javaScriptEnabled && blockNetworkLoads && !allowFileAccess && !allowContentAccess && !domStorageEnabled)
                }
                check(web()!!.url == HtmlPreview.BASE)
            }
            fun enabled(id: Int) = doc.frame.all().single { it.contentDescription == msg(id) }.isEnabled
            waitFor("correct web controls at top") { !enabled(R.string.previous_page) && enabled(R.string.next_page) }
            if (local) {
                capture("html")
                tap(doc, msg(R.string.find_text))
                edit(msg(R.string.find_text), "黄昏时分")
                click(msg(R.string.find_next))
                // Chromium animates a find result into view. Wait for the animation to finish
                // before testing page-up, or a later animation frame overrides the test scroll.
                var offset = -1
                var changed = 0L
                waitFor("search visible HTML") {
                    val y = web()?.scrollY ?: 0
                    if (y != offset) { offset = y; changed = SystemClock.uptimeMillis() }
                    y > 0 && SystemClock.uptimeMillis() - changed > 450
                }
                tap(doc, msg(R.string.previous_page))
                waitFor("web page up") { (web()?.scrollY ?: offset) < offset }
                note("Web search found text below the viewport and page-up scrolled back")
            }
            tap(doc, msg(R.string.font_larger))
            waitFor("web text zoom") { web()?.settings?.textZoom == 110 && has("110%") }
            waitFor("web page can move down") { enabled(R.string.next_page) }
            tap(doc, msg(R.string.next_page))
            waitFor("web page down") { (web()?.scrollY ?: 0) > 0 && enabled(R.string.previous_page) }
            select(R.string.html_source)
            source()
            if (local) capture("html-source")
            tap(doc, msg(R.string.find_text))
            edit(msg(R.string.find_text), "湖心小岛")
            click(msg(R.string.find_next))
            fun highlighted() = waitFor("HTML syntax and search") {
                val text = code()
                text != null && text.getSpans(0, text.length, BackgroundColorSpan::class.java).size == 1
            }
            highlighted()
            select(R.string.html_page)
            page()
            ui { check(web()!!.scrollY > 0 && web()!!.settings.textZoom == 110) }
            if (!local) {
                doc = recreateReader(doc)
                page()
                waitFor("restored web scroll") { (web()?.scrollY ?: 0) > 0 && has("110%") }
            }
            select(R.string.html_source)
            source()
            highlighted()
            note("$prefix HTML page, restrictions, scroll, zoom, switch, source highlighting and search passed")
        } finally {
            ui { doc.finish() }
            waitFor("return from HTML") { screen.active && doc.isDestroyed && !tab.loading }
        }
    } finally { runner.removeMonitor(monitor) }
}

private fun ContentChecks.readMarkdown(name: String, local: Boolean) = checkDocument(name) { doc ->
    val prefix = if (local) "Local" else "SMB"
    fun web() = doc.frame.all().filterIsInstance<WebView>().singleOrNull { it.isShown }
    fun source() = waitFor("intact Markdown source and colors") {
        val text = doc.frame.all().filterIsInstance<TextView>().singleOrNull {
            it.isShown && it.text.toString() == ReaderFixtures.markdown
        }?.text as? Spanned
        text != null && text.getSpans(0, text.length, ForegroundColorSpan::class.java).size >= 5 &&
            web() == null && (!screen.tv || doc.frame.findFocus() is ScrollView)
    }
    fun layout() = waitFor("Markdown layout") {
        val view = web()
        view != null && view.progress == 100 && view.title == "Markdown" && view.contentHeight > 0 &&
            doc.active && doc.hasWindowFocus() && (!screen.tv || view.hasFocus())
    }
    fun select(id: Int) {
        if (screen.tv) {
            key(doc, KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("Markdown TV focus") { (doc.frame.findFocus() as? TextView)?.text == msg(id) }
            key(doc, KeyEvent.KEYCODE_DPAD_CENTER)
        } else click(msg(id))
    }
    waitFor("Markdown controls") { has(msg(R.string.markdown_layout)) && has(msg(R.string.html_source)) }
    if (WebView.getCurrentWebViewPackage() == null) {
        source()
        note("$prefix Markdown source fallback passed without a system WebView")
    } else {
        layout()
        lateinit var first: WebView
        ui {
            first = web()!!
            with(first.settings) {
                check(!javaScriptEnabled && blockNetworkLoads && !allowFileAccess && !allowContentAccess)
            }
        }
        tap(doc, msg(R.string.font_larger))
        waitFor("Markdown zoom") { web()?.settings?.textZoom == 110 && has("110%") }
        select(R.string.html_source)
        source()
        select(R.string.markdown_layout)
        layout()
        ui { check(web() === first && web()!!.settings.textZoom == 110) }
        note("$prefix Markdown offline layout, original source, colors, zoom and switch passed")
    }
}

private fun ContentChecks.openMarkupSource(name: String) {
    val markdown = MarkdownPreview.supports(name)
    val kind = if (markdown) "Markdown" else "HTML"
    val monitor = runner.addMonitor(DocumentActivity::class.java.name, null, false)
    try {
        ui { screen.entryOptions(tab, tab.rows.single { it.item.name == name }) }
        click(msg(R.string.preview_code))
        val doc = runner.waitForMonitorWithTimeout(monitor, 15_000) as DocumentActivity
        try {
            waitFor("open $kind directly as source") {
                doc.active && if (markdown) has("# 清晨骑行") && has("**白鹭**")
                    else has("<!doctype html>") && has("DuoShelf-HTML-111")
            }
            ui { check(doc.frame.all().none { it is WebView }) }
            note("$kind source menu opens directly without creating WebView")
        } finally {
            ui { doc.finish() }
            waitFor("return from source") { screen.active && doc.isDestroyed && !tab.loading }
        }
    } finally { runner.removeMonitor(monitor) }
}

private fun ContentChecks.readLegacy(files: List<File>, local: Boolean) {
    checkDocument(files[0].name) {
        waitFor("DOC body") { has("Intro link") && has("中文正文") }
        ui { check(!has("obsolete") && !has("HYPERLINK") && !has("删除隐藏")) }
    }
    checkDocument(files[1].name) { doc ->
        waitFor("XLS date, formula cache") { has("路线预算") && has("湖岸") && has("2026-01-22") && has("380.25") }
        if (screen.tv) waitFor("TV XLS focus") { doc.frame.findFocus() is android.widget.HorizontalScrollView }
        if (local) capture("xls")
        tap(doc, msg(R.string.next_page))
        waitFor("XLS second visible sheet") { has("第二天") && has("山顶") }
        ui { check(!doc.frame.all().single { it.contentDescription == msg(R.string.next_page) }.isEnabled) }
        tap(doc, msg(R.string.previous_page))
        waitFor("return to XLS") { has("路线预算") }
    }
    checkDocument(files[2].name) { doc ->
        waitFor("PPT first visible slide") { has("第一页") && (!screen.tv || doc.frame.findFocus() is ScrollView) }
        ui { check(!has("orphaned") && !has("speaker notes") && !has("deleted")) }
        if (screen.tv) key(doc, KeyEvent.KEYCODE_DPAD_RIGHT) else tap(doc, msg(R.string.next_page))
        waitFor("PPT second slide") { has("Slide 2") && has("Café") }
        ui { check(!has("previous save") && !has("hidden")) }
    }
    checkDocument(files[3].name) {
        waitFor("protected DOC") { has(msg(R.string.office_encrypted)) && has(msg(R.string.open_in_app)) && !has("Intro link") }
    }
    note((if (local) "Local" else "SMB") + " Office 97-2003 body, protected DOC, XLS dates, formula cache, sheet and slide order passed")
}

internal fun ContentChecks.readers(profile: Profile, login: Login, source: File) {
    require(context.packageName == "cn.k90.smb.qa" && login.server.host in setOf("10.0.2.2", "127.0.0.1"))
    val docs = File(source, "图书").apply { check(mkdir()) }
    val pdf = File(docs, "湖岸手册.PDF").apply { writeBytes(ReaderFixtures.pdf()) }
    val epub = File(docs, "湖边散记.ePub").apply { writeBytes(ReaderFixtures.epub()) }
    val mobi = File(docs, "湖边散记.MOBI").apply { writeBytes(ReaderFixtures.kindle(false)) }
    val azw3 = File(docs, "湖边散记.azw3").apply { writeBytes(ReaderFixtures.kindle(true)) }
    val locked = File(docs, "受保护.mobi").apply { writeBytes(ReaderFixtures.kindle(false, locked = true)) }
    val code = File(docs, "Lakes.kt").apply { writeText(ReaderFixtures.code) }
    val markdown = File(docs, "骑行笔记.MD").apply { writeText(ReaderFixtures.markdown) }
    val page = File(docs, "湖岸漫步.HTML").apply { writeText(ReaderFixtures.webpage()) }
    val broken = File(docs, "不完整.pdf").apply { writeText("not a document") }
    val office = listOf(
        File(docs, "手记.DOC").apply { writeBytes(legacyWordFile()) },
        File(docs, "预算.xls").apply { writeBytes(ReaderFixtures.ledger()) },
        File(docs, "演示.Ppt").apply { writeBytes(legacySlidesFile()) },
        File(docs, "加密.doc").apply { writeBytes(legacyWordFile(0x300)) }
    )
    val original = epub.readBytes()
    go(Place.Device(docs))
    readPdf(pdf.name, true)
    for (book in listOf(epub, mobi, azw3)) readBook(book.name, true)
    readCode(code.name, true)
    openMarkupSource(page.name)
    openMarkupSource(markdown.name)
    readMarkdown(markdown.name, true)
    readHtml(page, true)
    readLegacy(office, true)
    protectedBook(locked.name)
    readPdf(broken.name, true, broken = true)
    check(epub.readBytes().contentEquals(original))
    remoteTree(login, "scratch").use { tree ->
        for (file in listOf(pdf, epub, mobi, azw3, locked, code, page, markdown) + office) tree.write("/" + file.name, file.length(), {}) { it.write(file.readBytes()) }
    }
    val share = Place.Share(profile.id, "scratch", "")
    val sibling = File(source, "排序对照").apply { check(mkdir()) }
    folderSort(Place.Device(docs), Place.Device(sibling), share)
    go(share)
    readPdf(pdf.name, false)
    for (book in listOf(epub, mobi, azw3)) readBook(book.name, false)
    readCode(code.name, false)
    readHtml(page, false)
    readMarkdown(markdown.name, false)
    readLegacy(office, false)
    protectedBook(locked.name)
    waitFor("document caches removed") { context.cacheDir.list().orEmpty().none { it.startsWith("document-") } }
    EpubBook.open(PreparedDocument(epub, epub.directoryEntry().item)) { true }.use { book ->
        epub.appendText("changed")
        check(runCatching { book.chapter(0) { true } }.exceptionOrNull() is LocalFailure)
    }
    check(epub.exists())
    MobiBook.open(PreparedDocument(azw3, azw3.directoryEntry().item)) { true }.use { book ->
        azw3.appendText("changed")
        check(runCatching { book.chapter(0) { true } }.exceptionOrNull() is LocalFailure)
    }
    check(azw3.exists())
    note("PDF zoom, jump range, EPUB chapter filter, font and search, modified source and private cache cleanup passed")
}
