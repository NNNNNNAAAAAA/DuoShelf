package cn.k90.smb

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.MotionEvent
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID

/** Read-only. Only a short-lived process-local ticket crosses the activity boundary. */
class DocumentActivity : Screen() {
    private class Session(val file: ViewerFile, val revision: Long) {
        val office = OfficePreview.supports(file.item.name)
        val epub = isEpub(file.item.name)
        var book: EpubBook? = null
        var chapter = 0
        val valid get() = file.remote == null || revision == Connections.revision
        var bytes: ByteArray? = null
        var document: PreviewDocument? = null
        var index = 0
        var scroll = 0
        var font = 16
        var encoding = TextPreview.encodings.first()
        var query = ""
        var hit = -1
    }

    companion object {
        private val waiting = linkedMapOf<String, Session>()
        internal fun intent(ctx: Context, file: ViewerFile): Intent {
            val token = UUID.randomUUID().toString()
            synchronized(waiting) {
                if (waiting.size >= 6) waiting.remove(waiting.keys.first())
                waiting[token] = Session(file, Connections.revision)
            }
            return Intent(ctx, DocumentActivity::class.java).putExtra("document", token)
        }
    }

    private lateinit var session: Session
    private lateinit var status: TextView
    private lateinit var body: LinearLayout
    private lateinit var content: ScrollView
    private lateinit var previous: View
    private lateinit var next: View
    private lateinit var position: TextView
    private lateinit var mode: TextView
    private var pendingReadingFocus = true
    @Volatile private var generation = 0
    @Volatile private var displayVersion = 0
    private var picker: android.app.Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra("document")
        val request = lastNonConfigurationInstance as? Session ?: synchronized(waiting) { waiting.remove(token) }
        if (request == null || !request.valid) {
            toast("请从目录重新打开文件")
            finish()
            return
        }
        session = request
        build()
        if (request.document == null) load() else showPage(request.scroll)
    }

    override fun onStart() {
        super.onStart()
        if (::session.isInitialized && !session.valid) finish()
    }
    override fun onDestroy() {
        generation++
        displayVersion++
        picker?.dismiss()
        if (!isChangingConfigurations && ::session.isInitialized) {
            session.book?.let { book -> background.execute { book.close() } }
        }
        super.onDestroy()
    }
    override fun onRetainNonConfigurationInstance(): Any? =
        if (::session.isInitialized) session.apply { scroll = content.scrollY } else null
    override fun back() = finish()

    private fun build() = with(ui) {
        val page = column().apply { pad(12, 8) }
        status = label("正在读取…", 12, muted).apply { singleLineEnd() }
        page.put(row().apply {
            put(iconButton(Glyph.BACK, "返回文件列表") { finish() }, 44, 44)
            flex(column().apply {
                put(label(session.file.item.name, 16, ink, true).apply { singleLineEnd() })
                put(status, top = 3)
            }, 10)
            put(iconButton(Glyph.SEARCH, "查找文字") { search() }, 44, 44, left = 5)
            put(iconButton(Glyph.OPEN, "打开方式") { external() }, 44, 44, left = 5)
        })
        body = column().apply { pad(13, 14) }
        content = scroll(body).apply {
            background = if (tv) ripple(card, 15) else shape(card, 15)
            isVerticalScrollBarEnabled = true
            isFocusable = true
            isFocusableInTouchMode = tv
            isFocusedByDefault = tv
            setOnKeyListener { _, key, event ->
                when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (event.action == KeyEvent.ACTION_DOWN) step(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                        true
                    }
                    else -> false
                }
            }
        }
        page.put(content, MATCH, 0, 1f, 10)
        previous = iconButton(Glyph.BACK, "上一页") { step(-1) }
        next = iconButton(Glyph.NEXT, "下一页") { step(1) }
        position = label("…", 13, accent, true).apply { gravity = Gravity.CENTER }
        mode = when {
            session.epub -> link("目录") { chapters() }
            session.office -> link("跳页") { jump() }
            else -> link("编码") { chooseEncoding() }
        }
        page.put(row().apply {
            put(previous, 42, 42)
            flex(position)
            put(next, 42, 42)
            put(mode, WRAP, left = 6)
            put(iconButton(Glyph.MINUS, "缩小字号") { zoom(-2) }, 42, 42, left = 5)
            put(iconButton(Glyph.PLUS, "放大字号") { zoom(2) }, 42, 42, left = 5)
        }, top = 9)
        display(page)
    }

    private fun load() {
        if (session.epub) { readChapter(session.chapter); return }
        val pass = ++generation
        val s = session
        val file = s.file
        val app = applicationContext
        val encoding = s.encoding
        val cached = s.bytes
        s.document = null
        pendingReadingFocus = true
        s.index = 0
        s.hit = -1
        status.text = if (s.office && file.remote != null) "正在临时读取 " + formatSize(file.item.size) else "正在读取…"
        position.text = "…"
        body.removeAllViews()
        fun valid() = generation == pass && s.valid
        async({
            if (s.office) {
                null to file.documentFile(app, ::valid) { OfficePreview.read(it, file.item.name, ::valid) }
            } else {
                val data = cached ?: file.prefix(app, TextPreview.BYTES, ::valid)
                data to TextPreview.decode(data, file.item.size > data.size, encoding)
            }
        }) { result ->
            if (!valid()) return@async
            result.onSuccess { (bytes, doc) ->
                s.bytes = bytes
                s.document = doc
                showPage()
            }.onFailure { error -> showFailure(error) }
        }
    }

    private fun showFailure(error: Throwable) {
        status.text = "暂时无法预览"
        position.text = "—"
        body.removeAllViews()
        body.put(ui.label(error.explain(), 15, ui.muted))
        val retry = ui.button("重试", false) { load() }
        body.put(retry, top = 14)
        if (session.book != null) body.put(ui.button("切换章节", false) { chapters() }, top = 9)
        body.put(ui.button("用其他应用打开") { external() }, top = 9)
        if (tv) retry.requestFocusFromTouch()
    }

    private fun chapters() {
        val s = session
        val book = s.book ?: return
        picker?.dismiss()
        picker = chapterPicker(book, s.chapter) { readChapter(it) }
    }

    private fun readChapter(chapter: Int, lastPage: Boolean = false) {
        val s = session
        if (!s.valid) { finish(); return }
        val book = s.book
        if (book != null && chapter !in book.chapters.indices) return
        val version = ++generation
        displayVersion++
        val app = applicationContext
        s.chapter = chapter
        s.document = null
        s.hit = -1
        pendingReadingFocus = true
        body.removeAllViews()
        status.text = if (book == null) s.file.readStatus("EPUB") else getString(R.string.chapter_loading, chapter + 1)
        position.text = "…"
        fun valid() = version == generation && s.valid
        background.execute {
            var opened = book
            val result = runCatching {
                val reader = book ?: EpubBook.open(s.file.prepareDocument(app, "EPUB", 128, ::valid) { done ->
                    handler.post { if (valid()) status.text = s.file.readStatus("EPUB", done) }
                }, ::valid).also { opened = it }
                reader.chapter(chapter, ::valid)
            }
            handler.post {
                if (!valid() || isFinishing || isDestroyed) {
                    if (book == null) opened?.let { created -> background.execute { created.close() } }
                    if (!s.valid) finish()
                    return@post
                }
                s.book = opened
                result.onFailure { showFailure(it) }.onSuccess { doc ->
                    s.document = doc
                    s.index = if (lastPage) doc.pages.lastIndex else 0
                    showPage()
                }
            }
        }
    }

    private fun jump() {
        val pages = session.document?.pages ?: return
        actions("选择预览页") {
            for ((i, page) in pages.withIndex()) {
                option(if (i == session.index) Glyph.CHECK else Glyph.FILE,
                    (i + 1).toString() + "   " + page.title.ifEmpty { page.text.trimStart().take(24) }) {
                    session.index = i
                    session.hit = -1
                    pendingReadingFocus = true
                    showPage()
                }
            }
        }
    }

    private fun chooseEncoding() = actions("选择文本编码") {
        for (charset in TextPreview.encodings) {
            option(if (charset == session.encoding) Glyph.CHECK else Glyph.FILE, charset) {
                session.encoding = charset
                load()
            }
        }
    }

    private fun external() {
        if (session.valid) openElsewhere(session.file, choose = true) else finish()
    }

    private fun zoom(delta: Int) {
        val font = (session.font + delta).coerceIn(12, 30)
        val fraction = content.scrollY.toDouble() / body.height.coerceAtLeast(1)
        session.font = font
        showPage()
        content.post { content.scrollTo(0, (body.height * fraction).toInt()) }
    }

    private fun step(delta: Int) {
        val pages = session.document?.pages ?: return
        val target = session.index + delta
        if (target !in pages.indices) {
            if (session.epub) readChapter(session.chapter + delta, lastPage = delta < 0)
            return
        }
        session.index = target
        session.hit = -1
        showPage()
    }

    private fun search() {
        if (session.document == null) return
        actions(if (session.epub) "在本章中查找" else "查找文字") {
            val input = ui.input("查找文字", session.query, "输入关键词")
            root.put(input)
            root.put(ui.button("查找下一处") {
                val query = input.text.toString().trim()
                if (query.isBlank()) return@button
                done()
                find(query.take(128))
            }, top = 10)
            input.setOnEditorActionListener { _, _, _ ->
                val query = input.text.toString().trim()
                if (query.isNotBlank()) { done(); find(query.take(128)) }
                true
            }
        }
    }

    private fun find(query: String) {
        val s = session
        val pages = s.document?.pages ?: return
        for (delta in 0..pages.size) {
            val index = (s.index + delta) % pages.size
            val start = if (delta == 0 && query == s.query) s.hit + 1 else 0
            val hit = pages[index].text.indexOf(query, start, ignoreCase = true)
            if (hit < 0) continue
            s.query = query
            s.hit = hit
            pendingReadingFocus = true
            s.index = index
            showPage()
            return
        }
        toast("预览范围内未找到匹配文字")
    }

    private fun showPage(y: Int = 0) {
        val s = session
        val document = s.document ?: return
        val page = document.pages[s.index]
        val displayPass = ++displayVersion
        val chapters = s.book?.chapters?.size
        status.text = when {
            chapters == null -> document.note
            document.pages.size == 1 -> getString(R.string.chapter_current, s.chapter + 1, document.note)
            else -> getString(R.string.chapter_parts, s.chapter + 1, s.index + 1, document.pages.size, document.note)
        }
        val counter = when {
            !tv || !wide -> R.string.document_pages
            page.rows.isEmpty() && document.pages.size > 1 -> R.string.document_tv_turn_pages
            else -> R.string.document_tv_tools
        }
        position.text = if (chapters == null) getString(counter, s.index + 1, document.pages.size)
            else getString(if (tv && wide) R.string.chapter_tv else R.string.document_pages, s.chapter + 1, chapters)
        val hasPrevious = s.index > 0 || s.chapter > 0
        val hasNext = s.index < document.pages.lastIndex || s.chapter + 1 < (chapters ?: 0)
        for ((view, enabled) in listOf(previous to hasPrevious, next to hasNext)) {
            if (!enabled && view.hasFocus()) content.requestFocus()
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else 0.35f
        }
        if (tv && content.hasFocus()) pendingReadingFocus = true
        body.removeAllViews()
        if (page.title.isNotBlank()) body.put(ui.label(page.title, 15, ui.accent, true), top = 2)
        if (page.rows.isNotEmpty()) {
            showSheet(page, y)
            return
        }
        val hit = s.hit
        val text = ui.label("", s.font, ui.ink).apply {
            if (!s.office && !s.epub) typeface = Typeface.MONOSPACE
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
            }
            // A multiplier also scales lines containing inline artwork, leaving a large blank gap.
            if (s.epub) {
                gravity = Gravity.TOP or Gravity.START
                setLineSpacing(textSize * .30f, 1f)
            } else setLineSpacing(0f, 1.28f)
            if (!tv) setTextIsSelectable(true)
            text = if (hit < 0) page.text else SpannableString(page.text).apply {
                setSpan(BackgroundColorSpan(ui.peach), hit, hit + s.query.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        body.put(text, top = if (page.title.isBlank()) 0 else 10)
        fun locate() {
            if (displayPass != displayVersion) return
            focusReadingWhenReady()
            val layout = text.layout
            content.scrollTo(0, if (hit >= 0 && layout != null)
                text.top + layout.getLineTop(layout.getLineForOffset(hit)) - dp(20) else y)
        }
        content.post {
            locate()
            val book = s.book ?: return@post
            if (page.pictures.isEmpty() || displayPass != displayVersion) return@post
            val width = text.width.coerceAtLeast(1)
            val illustrationOnly = page.text.trim().length <= page.pictures.sumOf { it.end - it.start + 2 }
            val ratio = when {
                illustrationOnly -> .79f
                tv && wide -> .43f
                else -> .56f
            }
            val height = (content.height * ratio).toInt().coerceAtLeast(1)
            fun valid() = displayVersion == displayPass && s.valid
            async({ book.illustrations(page, width, ::valid) }) { result ->
                if (!valid()) return@async
                result.onSuccess { images ->
                    text.applyPictures(images, width, height)
                    if (hit >= 0 || y > 0) text.post { locate() }
                }
            }
        }
    }

    private fun showSheet(page: PreviewPage, y: Int) = with(ui) {
        val table = column().apply { setBackgroundColor(line); pad(1) }
        val strip = HorizontalScrollView(this@DocumentActivity).apply {
            isHorizontalScrollBarEnabled = true
            isFocusable = true
            isFocusableInTouchMode = tv
            addView(table)
        }
        var offset = 0
        var match: TextView? = null
        val count = page.rows.first().size
        for ((i, record) in page.rows.withIndex()) {
            val row = row().apply { isBaselineAligned = false }
            for (j in 0 until count) {
                val value = record.getOrNull(j).orEmpty()
                val head = i == 0 || j == 0
                val highlight = session.hit >= offset && session.hit < offset + value.length
                val cell = label(value, (session.font - 2).coerceAtLeast(12), if (head) accent else ink, head).apply {
                    pad(8, 8)
                    setBackgroundColor(when {
                        highlight -> peach
                        head -> mint
                        i % 2 == 0 -> bg
                        else -> card
                    })
                    if (!tv && !head) setTextIsSelectable(true)
                }
                if (highlight) match = cell
                if (j < record.size) offset += value.length + 1
                row.put(cell, if (j == 0) 58 else 9 * session.font, MATCH, left = if (j == 0) 0 else 1)
            }
            table.put(row, WRAP, top = if (i == 0) 0 else 1)
        }
        body.put(strip, top = 10)
        content.post {
            val cell = match
            val row = cell?.parent as? View
            content.scrollTo(0, if (row == null) y else strip.top + row.top - dp(12))
            if (cell != null) strip.scrollTo((cell.left - dp(12)).coerceAtLeast(0), 0)
            focusReadingWhenReady()
        }
    }

    private fun readingTarget(): View =
        (body.getChildAt(body.childCount - 1) as? HorizontalScrollView) ?: content

    // A TV can give focus to the first toolbar button during its first window layout.
    // Wait for both the window and the document, then move focus exactly once.
    private fun focusReadingWhenReady() {
        if (!tv || !pendingReadingFocus || !hasWindowFocus() || session.document == null) return
        val target = readingTarget()
        if (target.isFocused || target.requestFocusFromTouch()) pendingReadingFocus = false
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && tv && ::content.isInitialized) content.post { focusReadingWhenReady() }
    }

    private var startX = 0f
    private var startY = 0f
    private var mayTurn = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (::session.isInitialized && session.epub && session.document != null) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    val bounds = android.graphics.Rect()
                    mayTurn = content.getGlobalVisibleRect(bounds) &&
                        bounds.contains(event.x.toInt(), event.y.toInt())
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> mayTurn = false
                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (mayTurn && event.eventTime - event.downTime < 500 &&
                        kotlin.math.abs(dx) > dp(60) && kotlin.math.abs(dx) > 2 * kotlin.math.abs(dy)) {
                        mayTurn = false
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        step(if (dx < 0f) 1 else -1)
                        return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private var toTools = false
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::content.isInitialized && tv) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                    // Switch on key-up so one press cannot also open the newly focused tool.
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        toTools = content.hasFocus() && session.document != null
                    if (toTools) {
                        if (event.action == KeyEvent.ACTION_UP) {
                            toTools = false
                            if (!event.isCanceled) mode.requestFocusFromTouch()
                        }
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP -> if ((mode.parent as? View)?.hasFocus() == true) {
                    if (event.action == KeyEvent.ACTION_DOWN)
                        readingTarget().requestFocusFromTouch()
                    return true
                }
            }
        }
        if (::session.isInitialized && event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) external()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
