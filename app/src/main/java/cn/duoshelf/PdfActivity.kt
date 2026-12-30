package cn.duoshelf

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.UUID
import kotlin.math.roundToInt

class PdfActivity : Screen() {
    private class Session(val file: ViewerFile, val revision: Long) {
        val valid get() = file.remote == null || revision == Connections.revision
        var prepared: PreparedDocument? = null
        var password: CharArray? = null
        var key: ReadingKey? = null
        var index = 0
        var count = 0
    }

    companion object {
        private val waiting = linkedMapOf<String, Session>()
        internal fun intent(ctx: Context, file: ViewerFile): Intent {
            val token = UUID.randomUUID().toString()
            synchronized(waiting) {
                if (waiting.size >= 6) waiting.remove(waiting.keys.first())
                waiting[token] = Session(file, Connections.revision)
            }
            return Intent(ctx, PdfActivity::class.java).putExtra("pdf", token)
        }
    }

    private lateinit var session: Session
    private val history by lazy { ReadingHistory(applicationContext) }
    private lateinit var status: TextView
    private lateinit var pageView: PhotoSurface
    private lateinit var detail: PdfDetail
    internal val showingDetail get() = detail.showing
    private lateinit var spinner: ProgressBar
    private lateinit var fallback: LinearLayout
    private lateinit var previous: View
    private lateinit var next: View
    private lateinit var position: TextView
    private lateinit var fit: TextView
    private lateinit var more: View
    private var channel: PdfChannel? = null
    private var initialFocus = true
    private val provider = PreviewRead()
    @Volatile private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra("pdf")
        val request = lastNonConfigurationInstance as? Session ?: synchronized(waiting) { waiting.remove(token) }
        if (request == null || !request.valid) {
            toast(msg(R.string.reopen_pdf))
            finish()
            return
        }
        session = request
        build()
        prepare()
    }

    override fun onStart() {
        super.onStart()
        if (::session.isInitialized && !session.valid) finish()
    }

    override fun onRetainNonConfigurationInstance(): Any? = if (::session.isInitialized) session else null

    override fun onDestroy() {
        generation++
        provider.cancel()
        channel?.close()
        if (::pageView.isInitialized) {
            detail.clear()
            pageView.overlay = null
            pageView.photo = null
        }
        if (::session.isInitialized && !isChangingConfigurations) {
            session.password?.fill('\u0000')
            session.prepared?.close()
        }
        super.onDestroy()
    }

    private fun build() = with(ui) {
        val page = column().apply { pad(10, 7) }
        status = label(msg(R.string.reading), 12, muted).apply { singleLineEnd() }
        val incoming = session.file.incoming != null
        more = iconButton(if (incoming) Glyph.DOWNLOAD else Glyph.OPEN,
            msg(if (incoming) R.string.incoming_save else R.string.open_with)) { external() }
        page.put(row().apply {
            put(iconButton(Glyph.BACK, msg(if (incoming) R.string.back else R.string.back_to_files)) { finish() }, 44, 44)
            flex(column().apply {
                put(label(session.file.item.name, 16, ink, true).apply { singleLineEnd() })
                put(status, top = 3)
            }, 10)
            put(more, 44, 44, left = 5)
        })
        pageView = PhotoSurface(ctx, ::step, ::zoomChanged).apply {
            isFocusable = true
            isFocusableInTouchMode = tv
            isFocusedByDefault = tv
            background = if (tv) ripple(line, 12) else shape(line, 12)
            setOnClickListener { toggleZoom() }
        }
        detail = PdfDetail(pageView) { slice ->
            if (pageView.photo != null) render(slice)
        }
        spinner = ProgressBar(ctx)
        fallback = column().apply { pad(18); background = shape(card, 18); visibility = View.GONE }
        page.put(FrameLayout(ctx).apply {
            addView(pageView, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(spinner, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
            addView(scroll(fallback).apply {
                isFillViewport = false
                visibility = View.GONE
            }, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
        }, MATCH, 0, 1f, 8)
        previous = iconButton(Glyph.BACK, msg(R.string.previous_page)) { step(-1) }
        next = iconButton(Glyph.NEXT, msg(R.string.next_page)) { step(1) }
        position = link(msg(R.string.go_to_page)) { jump() }.apply {
            singleLineEnd()
            contentDescription = msg(R.string.go_to_page)
        }
        fit = link(msg(R.string.fit_width_short)) { toggleZoom() }.apply { contentDescription = msg(R.string.fit_width) }
        page.put(row().apply {
            put(previous, 42, 42)
            flex(position)
            put(next, 42, 42)
            put(iconButton(Glyph.MINUS, msg(R.string.zoom_out)) { pageView.zoomAt(pageView.zoom / 1.5f) }, 42, 42, left = 5)
            put(fit, 58, 44)
            put(iconButton(Glyph.PLUS, msg(R.string.zoom_in)) { pageView.zoomAt(pageView.zoom * 1.5f) }, 42, 42)
        }, top = 7)
        display(page)
    }

    private fun prepare() {
        val s = session
        val version = ++generation
        channel?.close()
        channel = null
        loading()
        val app = applicationContext
        fun valid() = version == generation && s.valid
        fun start(copy: PreparedDocument) {
            s.prepared = copy
            channel = PdfChannel(app, copy, ::valid, { s.password }, ::show, ::failed)
            pageView.post { if (valid()) render() }
        }
        val copy = s.prepared
        if (copy != null) { start(copy); return }
        status.text = s.file.readStatus("PDF")
        val signal = provider.begin(s.file)
        background.execute {
            val result = runCatching {
                val prepared = s.file.prepareDocument(app, "PDF", 256, ::valid, signal) { done ->
                    handler.post { if (valid()) status.text = s.file.readStatus("PDF", done) }
                }
                try {
                    prepared to ReadingKey.of(s.file, prepared)
                } catch (error: Throwable) {
                    prepared.close()
                    throw error
                }
            }
            handler.post {
                if (!valid() || isDestroyed || isFinishing) {
                    result.getOrNull()?.first?.close()
                    if (!s.valid) finish()
                } else result.onSuccess { (prepared, key) ->
                    s.key = key
                    s.index = history.read(key)?.part ?: 0
                    loading()
                    start(prepared)
                }.onFailure { failure(it.explain()) }
            }
        }
    }

    private fun loading() {
        detail.clear()
        pageView.photo = null
        pageView.visibility = View.VISIBLE
        (fallback.parent as View).visibility = View.GONE
        spinner.visibility = View.VISIBLE
        status.text = getString(R.string.pdf_opening, session.index + 1)
        updatePosition()
    }

    private fun render(slice: PdfSlice? = null) {
        if (!session.valid) { finish(); return }
        val width = pageView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = pageView.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        channel?.render(PdfRequest(session.index, width, height, slice))
    }

    private fun show(request: PdfRequest, count: Int, bitmap: Bitmap) {
        if (isFinishing || isDestroyed || !session.valid || request.page != session.index) {
            bitmap.recycle()
            if (!session.valid) finish()
            return
        }
        if (request.detail != null) {
            detail.accept(request.detail, bitmap)
            return
        }
        session.count = count
        history.save(session.key, ReadingMark(part = request.page))
        spinner.visibility = View.GONE
        pageView.contentDescription = getString(R.string.pdf_description, session.index + 1, count)
        pageView.photo = Photo(bitmap, bitmap.width, bitmap.height, 0, false)
        updatePosition()
        focusPage()
    }

    private fun updatePosition() {
        val s = session
        position.text = if (s.count == 0) msg(R.string.go_to_page) else getString(R.string.document_pages, s.index + 1, s.count)
        position.isEnabled = s.count > 1
        for ((control, enabled) in listOf(previous to (s.index > 0), next to (s.index + 1 < s.count))) {
            if (!enabled && control.hasFocus()) pageView.requestFocus()
            control.isEnabled = enabled
            control.alpha = if (enabled) 1f else .35f
        }
    }

    private fun zoomChanged(value: Float) {
        if (!::fit.isInitialized || pageView.photo == null) return
        val fillsWidth = widthZoom() <= 1.05f
        fit.text = if (value > 1f) msg(R.string.full_page) else if (fillsWidth) "2×" else msg(R.string.fit_width_short)
        fit.contentDescription = if (value > 1f) msg(R.string.fit_page) else if (fillsWidth) msg(R.string.zoom_double) else msg(R.string.fit_width)
        val help = when {
            tv && wide && value > 1f -> msg(R.string.pdf_tv_pan)
            tv && wide -> msg(R.string.pdf_tv_hint)
            value > 1f -> msg(R.string.drag_to_pan)
            else -> msg(R.string.swipe_hint)
        }
        status.text = getString(R.string.pdf_zoom, (value * 100).roundToInt(), help)
    }

    private fun widthZoom(): Float {
        val bitmap = pageView.photo?.image ?: return 1f
        return pageView.width.toFloat() * bitmap.height / (pageView.height.coerceAtLeast(1) * bitmap.width.toFloat())
    }

    private fun toggleZoom() {
        val widthFit = widthZoom()
        val target = if (pageView.zoom > 1f) 1f else if (widthFit > 1.05f) widthFit else 2f
        // Start a width-fit page at its top edge so the title and first lines remain visible.
        pageView.zoomAt(target, pageView.width / 2f, 0f)
    }

    private fun step(delta: Int) {
        val target = session.index + delta
        if (target !in 0 until session.count || channel == null) return
        session.index = target
        loading()
        render()
    }

    private fun jump() {
        if (session.count < 2) return
        val dialog = Actions(this, msg(R.string.jump_to_page))
        val field = ui.input(msg(R.string.page_number), (session.index + 1).toString(), type = InputType.TYPE_CLASS_NUMBER)
        field.imeOptions = EditorInfo.IME_ACTION_GO
        field.filters = arrayOf(InputFilter.LengthFilter(9))
        fun go() {
            val page = field.text.toString().toIntOrNull()
            if (page == null || page !in 1..session.count) {
                field.error = getString(R.string.pdf_range, session.count)
                return
            }
            dialog.done()
            initialFocus = true
            step(page - 1 - session.index)
        }
        field.setOnEditorActionListener { _, _, _ -> go(); true }
        dialog.root.put(ui.label(getString(R.string.pdf_range, session.count), 14, ui.muted))
        dialog.root.put(field, top = 8)
        dialog.root.put(ui.button(msg(R.string.go)) { go() }, top = 12)
        dialog.show()
        field.requestFocus()
    }

    private fun failed(request: PdfRequest, error: Throwable) {
        if (!session.valid || error is Stopped) { finish(); return }
        if (request.detail != null && pageView.photo != null) {
            // The base page remains usable if an optional high-resolution pass fails.
            channel?.close()
            channel = null
            val v = generation
            channel = PdfChannel(applicationContext, requireNotNull(session.prepared),
                { generation == v && session.valid }, { session.password }, ::show, ::failed)
            return
        }
        // A stale sheet number or an unreadable saved page must not lock the entire PDF.
        if (error !is PdfPassword && session.count == 0 && request.page > 0) {
            session.index = 0
            prepare()
            return
        }
        if (error is PdfPassword) {
            val wrong = session.password != null
            session.password?.fill('\u0000')
            session.password = null
            if (Build.VERSION.SDK_INT >= 35) {
                failure(if (wrong) msg(R.string.pdf_password_wrong) else msg(R.string.pdf_needs_password), locked = true)
            } else failure(msg(R.string.pdf_locked))
        } else failure(error.explain())
    }

    private fun failure(reason: String, locked: Boolean = false) {
        channel?.close()
        channel = null
        spinner.visibility = View.GONE
        status.text = if (locked) msg(R.string.pdf_protected) else msg(R.string.preview_unavailable)
        pageView.visibility = View.INVISIBLE
        fallback.removeAllViews()
        fallback.visibility = View.VISIBLE
        (fallback.parent as View).visibility = View.VISIBLE
        fallback.put(ui.label(reason, 15, ui.ink))
        if (locked) {
            val key = ui.input(msg(R.string.pdf_password), placeholder = msg(R.string.pdf_enter_password),
                type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            key.filters = arrayOf(InputFilter.LengthFilter(256))
            key.imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            fun unlock() {
                if (key.text.isEmpty()) { key.error = msg(R.string.password_required); return }
                session.password = CharArray(key.length()).also { key.text.getChars(0, key.length(), it, 0) }
                key.text.clear()
                initialFocus = true
                prepare()
            }
            key.setOnEditorActionListener { _, _, _ -> unlock(); true }
            fallback.put(key, top = 12)
            fallback.put(ui.button(msg(R.string.open_pdf)) { unlock() }, top = 10)
            key.requestFocus()
        } else {
            val retry = ui.button(msg(R.string.retry), false) {
                session.prepared?.close()
                session.prepared = null
                initialFocus = true
                prepare()
            }
            fallback.put(retry, top = 12)
            if (tv) retry.requestFocusFromTouch()
        }
        val other = if (session.file.incoming != null) R.string.incoming_save else R.string.open_in_app
        fallback.put(ui.button(msg(other), false) { external() }, top = 8)
    }

    private fun external() {
        if (session.valid) previewAction(session.file) else finish()
    }

    private fun focusPage() {
        if (tv && hasWindowFocus() && initialFocus && pageView.photo != null && pageView.requestFocusFromTouch())
            initialFocus = false
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::pageView.isInitialized) pageView.post { focusPage() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::pageView.isInitialized) return super.dispatchKeyEvent(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        val key = event.keyCode
        if (key == KeyEvent.KEYCODE_MENU) {
            if (down && event.repeatCount == 0) external()
            return true
        }
        if (pageView.hasFocus()) {
            val zoom = pageView.zoom > 1f
            val by = dp(84).toFloat()
            when (key) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A ->
                    if (down && event.repeatCount == 0) toggleZoom()
                KeyEvent.KEYCODE_DPAD_LEFT -> if (down) { if (zoom) pageView.pan(by, 0f) else step(-1) }
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) { if (zoom) pageView.pan(-by, 0f) else step(1) }
                KeyEvent.KEYCODE_DPAD_UP -> if (down) { if (zoom) pageView.pan(0f, by) else more.requestFocus() }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (down) {
                    if (zoom) pageView.pan(0f, -by) else if (!position.requestFocus()) fit.requestFocus()
                }
                else -> return super.dispatchKeyEvent(event)
            }
            return true
        }
        if (tv && pageView.isShown && (key == KeyEvent.KEYCODE_DPAD_UP && (fit.parent as View).hasFocus() ||
                key == KeyEvent.KEYCODE_DPAD_DOWN && (more.parent as View).hasFocus())) {
            if (down) pageView.requestFocusFromTouch()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun back() {
        if (::pageView.isInitialized && pageView.zoom > 1f) pageView.zoomAt(1f) else finish()
    }
}
