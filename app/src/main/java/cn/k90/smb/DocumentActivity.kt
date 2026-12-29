package cn.k90.smb

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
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
    private class Session(val file: ViewerFile, val revision: Long, asText: Boolean) {
        val html = if (TextPreview.hasLayout(file.item.name))
            HtmlState(!asText, MarkdownPreview.supports(file.item.name)) else null
        val office = OfficePreview.supports(file.item.name)
        val bookKind = ebookKind(file.item.name)
        val ebook get() = bookKind != null
        var book: ReadingBook? = null
        var colors = true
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
        internal fun intent(ctx: Context, file: ViewerFile, asText: Boolean = false): Intent {
            val token = UUID.randomUUID().toString()
            synchronized(waiting) {
                if (waiting.size >= 6) waiting.remove(waiting.keys.first())
                waiting[token] = Session(file, Connections.revision, asText)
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
    private var html: HtmlPane? = null
    private var pendingReadingFocus = true
    @Volatile private var generation = 0
    @Volatile private var displayVersion = 0
    private var picker: android.app.Dialog? = null
    private val provider = PreviewRead()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra("document")
        val request = lastNonConfigurationInstance as? Session ?: synchronized(waiting) { waiting.remove(token) }
        if (request == null || !request.valid) {
            toast(msg(R.string.reopen_from_folder))
            finish()
            return
        }
        session = request
        build()
        if (request.document == null) load() else showPage(request.scroll, restorePosition = request.html != null)
    }

    override fun onStart() {
        super.onStart()
        if (::session.isInitialized && !session.valid) finish()
    }
    override fun onResume() {
        super.onResume()
        html?.current?.onResume()
    }
    override fun onPause() {
        html?.current?.onPause()
        super.onPause()
    }
    override fun onDestroy() {
        html?.dispose()
        generation++
        displayVersion++
        provider.cancel()
        picker?.dismiss()
        if (!isChangingConfigurations && ::session.isInitialized) {
            session.book?.let { book -> background.execute { book.close() } }
        }
        super.onDestroy()
    }
    override fun onRetainNonConfigurationInstance(): Any? =
        if (::session.isInitialized) {
            html?.remember()
            if (content.visibility == View.VISIBLE) session.scroll = content.scrollY
            session
        } else null
    override fun back() = finish()

    private fun build() = with(ui) {
        val page = column().apply { pad(12, 8) }
        val incoming = session.file.incoming != null
        status = label(msg(R.string.reading), 12, muted).apply { singleLineEnd() }
        page.put(row().apply {
            put(iconButton(Glyph.BACK, msg(if (incoming) R.string.back else R.string.back_to_files)) { finish() }, 44, 44)
            flex(column().apply {
                put(label(session.file.item.name, 16, ink, true).apply { singleLineEnd() })
                put(status, top = 3)
            }, 10)
            put(iconButton(Glyph.SEARCH, msg(R.string.find_text)) { search() }, 44, 44, left = 5)
            put(iconButton(if (incoming) Glyph.DOWNLOAD else Glyph.OPEN,
                msg(if (incoming) R.string.incoming_save else R.string.open_with)) { external() }, 44, 44, left = 5)
        })
        session.html?.let { state ->
            html = HtmlPane(this@DocumentActivity, state, ::switchHtml).also { it.attach(page) }
            // WebView can reflow after a zoom, resize or embedded image decode.
            // Reflect the actual scroll limits, without a timer or script in the page.
            page.viewTreeObserver.addOnPreDrawListener {
                html?.current?.let { view ->
                    paging(view, view.canScrollVertically(-1), view.canScrollVertically(1))
                }
                true
            }
        }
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
        previous = iconButton(Glyph.BACK, msg(R.string.previous_page)) { step(-1) }
        next = iconButton(Glyph.NEXT, msg(R.string.next_page)) { step(1) }
        position = label("…", 13, accent, true).apply { gravity = Gravity.CENTER }
        mode = when {
            session.ebook -> link(msg(R.string.contents)) { chapters() }
            session.office -> link(msg(R.string.go_to_page)) { jump() }
            else -> link(msg(R.string.encoding)) { chooseEncoding() }
        }
        page.put(row().apply {
            put(previous, 42, 42)
            flex(position)
            put(next, 42, 42)
            put(mode, WRAP, left = 6)
            put(iconButton(Glyph.MINUS, msg(R.string.font_smaller)) { zoom(-2) }, 42, 42, left = 5)
            put(iconButton(Glyph.PLUS, msg(R.string.font_larger)) { zoom(2) }, 42, 42, left = 5)
        }, top = 9)
        display(page)
    }

    private fun switchHtml(page: Boolean) {
        val state = session.html ?: return
        if (session.document == null) return
        if (state.page == page) {
            if (tv) readingTarget().requestFocusFromTouch()
            return
        }
        if (!state.page) session.scroll = content.scrollY
        state.page = page
        pendingReadingFocus = true
        showPage(session.scroll, restorePosition = true)
    }

    private fun load() {
        if (session.ebook) { readChapter(session.chapter); return }
        val pass = ++generation
        val s = session
        val file = s.file
        val app = applicationContext
        val signal = provider.begin(file)
        val encoding = s.encoding
        val cached = s.bytes
        html?.let {
            it.remember()
            it.dispose()
            content.visibility = View.VISIBLE
        }
        s.document = null
        pendingReadingFocus = true
        s.index = 0
        s.hit = -1
        status.text = if (s.office && (file.remote != null || file.incoming != null) && file.item.size > 0)
            msg(R.string.reading_temporary, formatSize(file.item.size)) else msg(R.string.reading)
        position.text = "…"
        body.removeAllViews()
        fun valid() = generation == pass && s.valid
        async({
            if (s.office) {
                null to file.documentFile(app, ::valid, signal) { OfficePreview.read(it, file.item.name, ::valid) }
            } else {
                // Probe one byte beyond the text prefix. Third-party size metadata can be missing or stale.
                val limit = TextPreview.limit(file.item.name)
                val data = cached ?: file.prefix(app, if (file.incoming == null) limit else limit + 1, ::valid, signal)
                val truncated = if (file.incoming == null) file.item.size > data.size else data.size > limit
                val prefix = if (data.size > limit) data.copyOf(limit) else data
                data to TextPreview.decode(prefix, truncated, encoding, file.item.name)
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
        status.text = msg(R.string.preview_unavailable)
        position.text = "—"
        body.removeAllViews()
        body.put(ui.label(error.explain(), 15, ui.muted))
        val retry = ui.button(msg(R.string.retry), false) { load() }
        body.put(retry, top = 14)
        if (session.book != null) body.put(ui.button(msg(R.string.change_chapter), false) { chapters() }, top = 9)
        val other = if (session.file.incoming != null) R.string.incoming_save else R.string.open_in_app
        body.put(ui.button(msg(other)) { external() }, top = 9)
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
        val kind = s.bookKind ?: return
        val book = s.book
        if (book != null && chapter !in book.chapters.indices) return
        val version = ++generation
        displayVersion++
        val app = applicationContext
        val signal = provider.begin(s.file)
        s.chapter = chapter
        s.document = null
        s.hit = -1
        pendingReadingFocus = true
        body.removeAllViews()
        status.text = if (book == null) s.file.readStatus(kind) else getString(R.string.chapter_loading, chapter + 1)
        position.text = "…"
        fun valid() = version == generation && s.valid
        background.execute {
            var opened = book
            val result = runCatching {
                val reader = book ?: run {
                    val source = s.file.prepareDocument(app, kind, 128, ::valid, signal) { done ->
                        handler.post { if (valid()) status.text = s.file.readStatus(kind, done) }
                    }
                    if (kind == "EPUB") EpubBook.open(source, ::valid) else MobiBook.open(source, ::valid)
                }.also { opened = it }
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
        actions(msg(R.string.select_page)) {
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

    private fun chooseEncoding() = actions(msg(R.string.select_encoding)) {
        if (html?.current == null) CodeSyntax.language(session.file.item.name)?.let { language ->
            option(if (session.colors) Glyph.CHECK else Glyph.FILE, msg(R.string.syntax_colors), language) {
                session.colors = !session.colors
                showPage(content.scrollY)
            }
        }
        for (charset in TextPreview.encodings) {
            option(if (charset == session.encoding) Glyph.CHECK else Glyph.FILE, charset.ifEmpty { msg(R.string.automatic) }) {
                session.encoding = charset
                load()
            }
        }
    }

    private fun external() {
        if (session.valid) previewAction(session.file) else finish()
    }

    private fun zoom(delta: Int) {
        html?.takeIf { it.current != null }?.let {
            it.zoom(delta)
            position.text = it.scale
            return
        }
        val font = (session.font + delta).coerceIn(12, 30)
        val fraction = content.scrollY.toDouble() / body.height.coerceAtLeast(1)
        session.font = font
        showPage()
        content.post { content.scrollTo(0, (body.height * fraction).toInt()) }
    }

    private fun step(delta: Int) {
        html?.current?.let {
            if (delta < 0) it.pageUp(false) else it.pageDown(false)
            return
        }
        val pages = session.document?.pages ?: return
        val target = session.index + delta
        if (target !in pages.indices) {
            if (session.ebook) readChapter(session.chapter + delta, lastPage = delta < 0)
            return
        }
        session.index = target
        session.hit = -1
        showPage()
    }

    private fun search() {
        if (session.document == null) return
        actions(if (session.ebook) msg(R.string.find_chapter) else msg(R.string.find_text)) {
            val last = html?.takeIf { it.current != null }?.query ?: session.query
            val input = ui.input(msg(R.string.find_text), last, msg(R.string.enter_query))
            root.put(input)
            root.put(ui.button(msg(R.string.find_next)) {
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
        html?.takeIf { it.current != null }?.let {
            it.find(query)
            return
        }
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
        toast(msg(R.string.text_not_found))
    }

    private fun paging(reader: View, hasPrevious: Boolean, hasNext: Boolean) {
        fun enable(button: View, enabled: Boolean) {
            if (button.isEnabled == enabled) return
            if (!enabled && button.hasFocus()) reader.requestFocus()
            button.isEnabled = enabled
            button.alpha = if (enabled) 1f else 0.35f
        }
        enable(previous, hasPrevious)
        enable(next, hasNext)
    }

    private fun showPage(y: Int = 0, restorePosition: Boolean = false) {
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
        val pane = html
        if (pane != null) {
            if (pane.show(document.html)) {
                content.visibility = View.GONE
                position.text = pane.scale
                pane.current?.post { focusReadingWhenReady() }
                return
            }
            content.visibility = View.VISIBLE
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
        paging(content, hasPrevious, hasNext)
        if (tv && content.hasFocus()) pendingReadingFocus = true
        body.removeAllViews()
        if (page.title.isNotBlank()) body.put(ui.label(page.title, 15, ui.accent, true), top = 2)
        if (page.rows.isNotEmpty()) {
            showSheet(page, y)
            return
        }
        val hit = s.hit
        val text = ui.label("", s.font, ui.ink).apply {
            if (!s.office && !s.ebook) typeface = Typeface.MONOSPACE
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
            }
            // A multiplier also scales lines containing inline artwork, leaving a large blank gap.
            if (s.ebook) {
                gravity = Gravity.TOP or Gravity.START
                setLineSpacing(textSize * .30f, 1f)
            } else setLineSpacing(0f, 1.28f)
            if (!tv) setTextIsSelectable(true)
            text = if (hit < 0 && (!s.colors || page.code.isEmpty())) page.text else SpannableStringBuilder(page.text).apply {
                if (s.colors) for ((from, to, tone) in page.code) {
                    val color = when (tone) {
                        CodeTone.KEYWORD -> ui.violet
                        CodeTone.TYPE -> ui.sky
                        CodeTone.CALL -> ui.blue
                        CodeTone.STRING -> ui.green
                        CodeTone.NUMBER -> ui.orange
                        CodeTone.COMMENT -> ui.muted
                        CodeTone.KEY -> ui.accent
                        CodeTone.TAG -> ui.rose
                    }
                    setSpan(ForegroundColorSpan(color), from, to, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (hit >= 0) setSpan(BackgroundColorSpan(ui.peach), hit, hit + s.query.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        body.put(text, top = if (page.title.isBlank()) 0 else 10)
        fun locate() {
            if (displayPass != displayVersion) return
            focusReadingWhenReady()
            val layout = text.layout
            content.scrollTo(0, if (!restorePosition && hit >= 0 && layout != null)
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
        html?.current ?: (body.getChildAt(body.childCount - 1) as? HorizontalScrollView) ?: content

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
        if (::session.isInitialized && session.ebook && session.document != null) {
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
                        toTools = (content.hasFocus() || html?.current?.hasFocus() == true) && session.document != null
                    if (toTools) {
                        if (event.action == KeyEvent.ACTION_UP) {
                            toTools = false
                            if (!event.isCanceled) (html?.alternative ?: mode).requestFocusFromTouch()
                        }
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> if ((html?.alternative?.parent as? View)?.hasFocus() == true) {
                    if (event.action == KeyEvent.ACTION_DOWN) readingTarget().requestFocusFromTouch()
                    return true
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
