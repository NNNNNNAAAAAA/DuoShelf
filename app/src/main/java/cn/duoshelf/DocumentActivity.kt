package cn.duoshelf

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
        // Keep the bounded preview for external one-shot providers, oversized logs and explicit source view.
        val txt = !asText && file.incoming == null && file.item.name.endsWith(".txt", true) &&
            file.item.size in 0..TextBook.LIMIT_MIB.toLong() * MIB
        val bookKind = if (txt) "TXT" else ebookKind(file.item.name)
        var style: ReaderStyle? = null
        var readingKey: ReadingKey? = null
        var restoreMark = true
        var offset = 0
        var recode = false
        var lastPage = false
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
    private val history by lazy { ReadingHistory(applicationContext) }
    private var reader: ReaderPages? = null
    private lateinit var panel: LinearLayout
    private lateinit var title: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var appearance: TextView
    private lateinit var tools: LinearLayout
    private lateinit var progress: android.widget.ProgressBar
    private val buttons = ArrayList<View>()
    private var saveLater: Runnable? = null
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
        if (request.ebook && request.style == null) request.style = history.style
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
        flushMark()
        html?.current?.onPause()
        super.onPause()
    }

    // A user returning to the list may immediately open another book. Android can defer
    // destruction of the previous activity until the new activity is idle.
    override fun finish() {
        super.finish()
        if (isFinishing) releaseBook()
    }

    private fun releaseBook() {
        if (!::session.isInitialized || !session.ebook) return
        generation++
        displayVersion++
        provider.cancel()
        flushMark()
        val opened = session.book ?: return
        session.book = null
        background.execute { opened.close() }
    }

    override fun onDestroy() {
        flushMark()
        html?.dispose()
        generation++
        displayVersion++
        provider.cancel()
        picker?.dismiss()
        if (!isChangingConfigurations) releaseBook()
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
        panel = page
        val incoming = session.file.incoming != null
        status = label(msg(R.string.reading), 12, muted).apply { singleLineEnd() }
        title = label(session.file.item.name, 16, ink, true).apply { singleLineEnd() }
        topBar = row().apply {
            fun tool(view: View, left: Int = 0) {
                buttons.add(view)
                put(view, 44, 44, left = left)
            }
            tool(iconButton(Glyph.BACK, msg(if (incoming) R.string.back else R.string.back_to_files)) { finish() })
            flex(column().apply {
                put(title)
                put(status, top = 3)
            }, 10)
            if (session.ebook) tool(link("Aa") { settings() }.apply {
                appearance = this
                contentDescription = msg(R.string.reader_settings)
                textSize = 17f
                pad(2)
            }, 3)
            tool(iconButton(Glyph.SEARCH, msg(R.string.find_text)) { search() }, 5)
            tool(iconButton(if (incoming) Glyph.DOWNLOAD else Glyph.OPEN,
                msg(if (incoming) R.string.incoming_save else R.string.open_with)) { external() }, 5)
        }
        page.put(topBar)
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
        page.put(content, MATCH, 0, 1f, if (session.ebook) 4 else 10)
        if (session.ebook) {
            content.addOnLayoutChangeListener { _, l, t, r, b, pl, pt, pr, pb ->
                if (r - l != pr - pl || b - t != pb - pt) content.post { reader?.layout() }
            }
            progress = android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 10_000
                isIndeterminate = false
            }
            page.put(progress, MATCH, 4)
        }
        previous = iconButton(Glyph.BACK, msg(R.string.previous_page)) { step(-1) }
        next = iconButton(Glyph.NEXT, msg(R.string.next_page)) { step(1) }
        position = label("…", 13, accent, true).apply { gravity = Gravity.CENTER }
        mode = when {
            session.ebook -> link(msg(R.string.contents)) { chapters() }
            session.office -> link(msg(R.string.go_to_page)) { jump() }
            else -> link(msg(R.string.encoding)) { chooseEncoding() }
        }
        tools = row().apply {
            put(previous, 42, 42)
            flex(position)
            put(next, 42, 42)
            put(mode, WRAP, left = 6)
            put(iconButton(Glyph.MINUS, msg(R.string.font_smaller)) { zoom(-2) }, 42, 42, left = 5)
            put(iconButton(Glyph.PLUS, msg(R.string.font_larger)) { zoom(2) }, 42, 42, left = 5)
        }
        page.put(tools, top = if (session.ebook) 3 else 9)
        if (session.ebook) {
            mode.maxWidth = dp(if (wide) 150 else 86)
            mode.fitCaption()
            position.fitCaption()
            for (i in 0 until tools.childCount) tools.getChildAt(i).takeIf { it !== position }?.let(buttons::add)
            applyStyle(requireNotNull(session.style))
        }
        display(page)
    }

    private fun applyStyle(style: ReaderStyle) {
        session.style = style
        val colors = palette(style.paper)
        colorReader(colors, panel, buttons)
        title.setTextColor(colors.ink)
        status.setTextColor(colors.soft)
        position.setTextColor(colors.accent)
        content.background = if (tv) ui.ripple(colors.paper, 12, colors.accent) else ui.shape(colors.paper, 0)
        content.isVerticalScrollBarEnabled = style.scroll
        progress.progressTintList = android.content.res.ColorStateList.valueOf(colors.accent)
        progress.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(colors.rule)
        reader?.restyle(style)
    }

    private fun saveStyle(style: ReaderStyle) {
        history.style = style
        applyStyle(style)
    }

    private fun settings() {
        readerSettings(session.style ?: return, if (session.txt) ::chooseEncoding else null, ::saveStyle)
    }

    private fun flushMark() {
        val task = saveLater ?: return
        handler.removeCallbacks(task)
        task.run()
    }

    private fun remember(mark: ReadingMark) {
        val id = session.readingKey ?: return
        saveLater?.let(handler::removeCallbacks)
        val task = Runnable {
            saveLater = null
            if (session.valid) history.save(id, mark)
        }
        saveLater = task
        if (active) handler.postDelayed(task, 300) else task.run()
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
        if (session.ebook) { readChapter(session.chapter, session.lastPage); return }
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
        val color = session.style?.let { palette(it.paper).soft } ?: ui.muted
        body.put(ui.label(error.explain(), 15, color))
        if (session.txt) body.put(ui.button(msg(R.string.select_encoding), false) { chooseEncoding() }, top = 10)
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
        flushMark()
        reader = null
        content.setOnScrollChangeListener(null)
        val app = applicationContext
        val signal = provider.begin(s.file)
        val changeEncoding = s.recode
        var encoding = s.encoding
        s.chapter = chapter
        s.lastPage = lastPage
        s.document = null
        s.hit = -1
        pendingReadingFocus = true
        body.removeAllViews()
        paging(content, false, false)
        status.text = if (book == null) s.file.readStatus(kind) else getString(R.string.chapter_loading, chapter + 1)
        position.text = "…"
        fun valid() = version == generation && s.valid
        background.execute {
            var opened = book
            var id = s.readingKey
            var resume: ReadingMark? = null
            var selected = chapter
            val result = runCatching {
                val reader = book ?: run {
                    val source = s.file.prepareDocument(app, kind, 128, ::valid, signal) { done ->
                        handler.post { if (valid()) status.text = s.file.readStatus(kind, done) }
                    }
                    try {
                        id = ReadingKey.of(s.file, source)
                        if (s.restoreMark) {
                            resume = history.read(id)
                            if (s.txt) encoding = resume?.encoding ?: encoding
                        }
                    } catch (error: Throwable) {
                        source.close()
                        throw error
                    }
                    when (kind) {
                        "TXT" -> TextBook.open(source, encoding, ::valid)
                        "EPUB" -> EpubBook.open(source, ::valid)
                        else -> MobiBook.open(source, ::valid)
                    }
                }.also { opened = it }
                if (book is TextBook && changeEncoding) book.recode(encoding, ::valid)
                selected = (resume?.chapter ?: chapter).takeIf { it in reader.chapters.indices } ?: 0
                reader.chapter(selected, ::valid)
            }
            handler.post {
                if (!valid() || isFinishing || isDestroyed) {
                    if (book == null) opened?.let { created -> background.execute { created.close() } }
                    if (!s.valid) finish()
                    return@post
                }
                s.book = opened
                s.readingKey = id
                s.encoding = encoding
                s.chapter = selected
                if (opened != null) s.restoreMark = false
                result.onFailure { showFailure(it) }.onSuccess { doc ->
                    s.document = doc
                    s.lastPage = false
                    s.recode = false
                    val mark = resume?.takeIf { it.chapter == selected && it.part in doc.pages.indices }
                    s.index = if (lastPage) doc.pages.lastIndex else mark?.part ?: 0
                    s.offset = if (lastPage) Int.MAX_VALUE else mark?.offset ?: 0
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
                if (session.txt) {
                    session.recode = true
                    session.restoreMark = false
                    session.chapter = 0
                    session.lastPage = false
                }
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
        session.style?.let {
            saveStyle(it.copy(font = (it.font + delta).coerceIn(12, 32)))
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
        if (reader?.turn(delta) == true) return
        val target = session.index + delta
        if (target !in pages.indices) {
            if (session.ebook) readChapter(session.chapter + delta, lastPage = delta < 0)
            return
        }
        session.index = target
        session.offset = if (delta < 0) Int.MAX_VALUE else 0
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
            s.offset = hit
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

    private fun showBook(book: ReadingBook, document: PreviewDocument, page: PreviewPage, pass: Int) {
        val s = session
        val count = book.chapters.size
        val label = book.chapters[s.chapter].label
        title.text = if (s.txt) s.file.item.name else page.title.ifBlank { label }
        if (tv && content.hasFocus()) pendingReadingFocus = true
        body.removeAllViews()
        content.setOnScrollChangeListener(null)
        val hit = if (s.hit >= 0) s.hit until s.hit + s.query.length else null
        val heading = if (s.index == 0) label else ""
        fun alive() = displayVersion == pass && s.valid
        val pages = ReaderPages(this, content, body, page, heading, hit,
            { alive() && !isDestroyed && !isFinishing }) { loc ->
            s.offset = loc.offset
            val before = loc.sheet > 0 || s.index > 0 || s.chapter > 0
            val after = loc.sheet + 1 < loc.sheets || s.index < document.pages.lastIndex || s.chapter + 1 < count
            paging(content, before, after)
            val counter = if (tv && wide) R.string.chapter_tv else R.string.document_pages
            position.text = if (loc.sheets == 1) getString(counter, s.chapter + 1, count)
                else getString(if (tv && wide) R.string.document_tv_turn_pages else R.string.document_pages,
                    loc.sheet + 1, loc.sheets)
            position.contentDescription = if (loc.sheets == 1) position.text
                else getString(R.string.reader_page, loc.sheet + 1, loc.sheets)
            val part = (s.index + (loc.sheet + 1.0) / loc.sheets) / document.pages.size
            progress.progress = ((s.chapter + part) / count * progress.max).toInt()
            remember(ReadingMark(s.chapter, s.index, s.offset, s.encoding))
            focusReadingWhenReady()
        }
        reader = pages
        pages.open(book, requireNotNull(s.style), s.offset, ::alive)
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
        s.book?.let {
            showBook(it, document, page, displayPass)
            return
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
        position.text = getString(counter, s.index + 1, document.pages.size)
        paging(content, s.index > 0, s.index < document.pages.lastIndex)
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
            setLineSpacing(0f, 1.28f)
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
        content.post { locate() }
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
                    val tap = !tv && event.eventTime - event.downTime < 250 &&
                        kotlin.math.abs(dx) < dp(7) && kotlin.math.abs(dy) < dp(7)
                    val swipe = event.eventTime - event.downTime < 500 &&
                        kotlin.math.abs(dx) > dp(60) && kotlin.math.abs(dx) > 2 * kotlin.math.abs(dy)
                    if (mayTurn && (swipe || tap)) {
                        mayTurn = false
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        val bounds = android.graphics.Rect()
                        content.getGlobalVisibleRect(bounds)
                        val fraction = (event.x - bounds.left) / bounds.width().coerceAtLeast(1)
                        when {
                            swipe -> step(if (dx < 0f) 1 else -1)
                            fraction < .29f -> step(-1)
                            fraction > .71f -> step(1)
                            else -> {
                                val visibility = if (tools.isShown) View.GONE else View.VISIBLE
                                topBar.visibility = visibility
                                tools.visibility = visibility
                            }
                        }
                        return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private var toTools = false
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::session.isInitialized && session.ebook && session.document != null &&
            event.keyCode in listOf(KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN)) {
            if (event.action == KeyEvent.ACTION_DOWN) step(if (event.keyCode == KeyEvent.KEYCODE_PAGE_UP) -1 else 1)
            return true
        }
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
                KeyEvent.KEYCODE_DPAD_DOWN -> if (session.ebook && topBar.hasFocus() ||
                    (html?.alternative?.parent as? View)?.hasFocus() == true) {
                    if (event.action == KeyEvent.ACTION_DOWN) readingTarget().requestFocusFromTouch()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> if (session.ebook && content.hasFocus() && !content.canScrollVertically(-1)) {
                    if (event.action == KeyEvent.ACTION_DOWN) appearance.requestFocusFromTouch()
                    return true
                } else if ((mode.parent as? View)?.hasFocus() == true) {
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
