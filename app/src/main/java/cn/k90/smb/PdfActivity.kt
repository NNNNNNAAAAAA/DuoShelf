package cn.k90.smb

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
    @Volatile private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra("pdf")
        val request = lastNonConfigurationInstance as? Session ?: synchronized(waiting) { waiting.remove(token) }
        if (request == null || !request.valid) {
            toast("请从目录重新打开 PDF")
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
        status = label("正在读取…", 12, muted).apply { singleLineEnd() }
        more = iconButton(Glyph.OPEN, "打开方式") { external() }
        page.put(row().apply {
            put(iconButton(Glyph.BACK, "返回文件列表") { finish() }, 44, 44)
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
        previous = iconButton(Glyph.BACK, "上一页") { step(-1) }
        next = iconButton(Glyph.NEXT, "下一页") { step(1) }
        position = link("跳页") { jump() }.apply {
            singleLineEnd()
            contentDescription = "跳页"
        }
        fit = link("适宽") { toggleZoom() }.apply { contentDescription = "适合宽度" }
        page.put(row().apply {
            put(previous, 42, 42)
            flex(position)
            put(next, 42, 42)
            put(iconButton(Glyph.MINUS, "缩小") { pageView.zoomAt(pageView.zoom / 1.5f) }, 42, 42, left = 5)
            put(fit, 58, 44)
            put(iconButton(Glyph.PLUS, "放大") { pageView.zoomAt(pageView.zoom * 1.5f) }, 42, 42)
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
        background.execute {
            val result = runCatching {
                s.file.prepareDocument(app, "PDF", 256, ::valid) { done ->
                    handler.post { if (valid()) status.text = s.file.readStatus("PDF", done) }
                }
            }
            handler.post {
                if (!valid() || isDestroyed || isFinishing) {
                    result.getOrNull()?.close()
                    if (!s.valid) finish()
                } else result.onSuccess(::start).onFailure { failure(it.explain()) }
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
        spinner.visibility = View.GONE
        pageView.contentDescription = getString(R.string.pdf_description, session.index + 1, count)
        pageView.photo = Photo(bitmap, bitmap.width, bitmap.height, 0, false)
        updatePosition()
        focusPage()
    }

    private fun updatePosition() {
        val s = session
        position.text = if (s.count == 0) "跳页" else getString(R.string.document_pages, s.index + 1, s.count)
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
        fit.text = if (value > 1f) "整页" else if (fillsWidth) "2×" else "适宽"
        fit.contentDescription = if (value > 1f) "适合整页" else if (fillsWidth) "放大两倍" else "适合宽度"
        val help = when {
            tv && wide && value > 1f -> "方向键平移 · 确认还原"
            tv && wide -> "左右翻页 · 确认放大 · 下键跳页"
            value > 1f -> "拖动查看"
            else -> "滑动翻页 · 点页码跳转"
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
        val dialog = Actions(this, "跳至指定页")
        val field = ui.input("页码", (session.index + 1).toString(), type = InputType.TYPE_CLASS_NUMBER)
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
        dialog.root.put(ui.button("跳转") { go() }, top = 12)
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
        if (error is PdfPassword) {
            val wrong = session.password != null
            session.password?.fill('\u0000')
            session.password = null
            if (Build.VERSION.SDK_INT >= 35) {
                failure(if (wrong) "密码不正确，或此 PDF 的加密方式暂不支持" else "这份 PDF 需要密码", locked = true)
            } else failure("PDF 需要密码或当前系统不支持此加密方式，请用其他应用打开")
        } else failure(error.explain())
    }

    private fun failure(reason: String, locked: Boolean = false) {
        channel?.close()
        channel = null
        spinner.visibility = View.GONE
        status.text = if (locked) "PDF · 密码保护" else "暂时无法预览"
        pageView.visibility = View.INVISIBLE
        fallback.removeAllViews()
        fallback.visibility = View.VISIBLE
        (fallback.parent as View).visibility = View.VISIBLE
        fallback.put(ui.label(reason, 15, ui.ink))
        if (locked) {
            val key = ui.input("PDF 密码", placeholder = "输入打开密码",
                type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            key.filters = arrayOf(InputFilter.LengthFilter(256))
            key.imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            fun unlock() {
                if (key.text.isEmpty()) { key.error = "请填写密码"; return }
                session.password = CharArray(key.length()).also { key.text.getChars(0, key.length(), it, 0) }
                key.text.clear()
                initialFocus = true
                prepare()
            }
            key.setOnEditorActionListener { _, _, _ -> unlock(); true }
            fallback.put(key, top = 12)
            fallback.put(ui.button("打开 PDF") { unlock() }, top = 10)
            key.requestFocus()
        } else {
            val retry = ui.button("重试", false) {
                session.prepared?.close()
                session.prepared = null
                initialFocus = true
                prepare()
            }
            fallback.put(retry, top = 12)
            if (tv) retry.requestFocusFromTouch()
        }
        fallback.put(ui.button("用其他应用打开", false) { external() }, top = 8)
    }

    private fun external() {
        if (session.valid) openElsewhere(session.file, choose = true) else finish()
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
