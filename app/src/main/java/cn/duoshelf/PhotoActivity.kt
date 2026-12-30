package cn.duoshelf

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.UUID
import java.util.concurrent.Executors

class PhotoActivity : Screen() {
    private class Gallery(val files: List<ViewerFile>, var index: Int, val revision: Long) {
        val current get() = files[index]
        val valid get() = current.remote == null || revision == Connections.revision
    }

    companion object {
        // A process-local ticket avoids sending long path lists through Binder or saving them to disk.
        private val waiting = linkedMapOf<String, Gallery>()
        private val decoder = Executors.newSingleThreadExecutor()

        internal fun intent(ctx: Context, items: List<ViewerFile>, index: Int): Intent {
            require(index in items.indices)
            val token = UUID.randomUUID().toString()
            synchronized(waiting) {
                if (waiting.size >= 6) waiting.remove(waiting.keys.first())
                waiting[token] = Gallery(items, index, Connections.revision)
            }
            return Intent(ctx, PhotoActivity::class.java).putExtra("album", token)
        }
    }

    private lateinit var album: Gallery
    private lateinit var picture: PhotoSurface
    private lateinit var titleView: TextView
    private lateinit var info: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var headerBar: View
    private lateinit var footerBar: View
    private lateinit var retry: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var previous: View
    private lateinit var next: View
    private lateinit var star: Symbol
    private lateinit var more: View
    private lateinit var help: TextView
    private val favorites by lazy { FavoriteStore(this) }
    private val provider = PreviewRead()
    @Volatile private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra("album")
        val request = lastNonConfigurationInstance as? Gallery ?: synchronized(waiting) { waiting.remove(token) }
        if (request == null) {
            toast(msg(R.string.reopen_image))
            finish()
            return
        }
        album = request
        frame.setBackgroundColor(Color.rgb(7, 16, 19))
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(0, mask)
        }
        buildViewer()
        load()
    }

    override fun onRetainNonConfigurationInstance(): Any? = if (::album.isInitialized) album else null

    private val hideTools = Runnable {
        if (active && picture.hasFocus() && picture.photo != null) {
            // Keep the focus targets laid out for the first key after the controls disappear.
            headerBar.visibility = View.INVISIBLE
            footerBar.visibility = View.INVISIBLE
        }
    }

    private fun revealTools() {
        if (!tv) return
        headerBar.visibility = View.VISIBLE
        footerBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideTools)
        handler.postDelayed(hideTools, 4000)
    }

    override fun onStop() {
        handler.removeCallbacks(hideTools)
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (!::album.isInitialized) return
        if (!album.valid) {
            toast(msg(R.string.image_reconnect))
            finish()
        } else {
            showStar()
            revealTools()
        }
    }

    override fun onDestroy() {
        generation++
        provider.cancel()
        if (::picture.isInitialized) picture.photo = null
        super.onDestroy()
    }

    private fun buildViewer() = with(ui) {
        val light = Color.rgb(196, 221, 218)
        val shade = Color.argb(230, 5, 16, 19)
        fun control(glyph: Glyph, description: String, action: () -> Unit) = icon(glyph, Color.WHITE).apply {
            contentDescription = description
            background = ripple(hero, 21)
            isFocusable = true
            setOnClickListener { action() }
        }
        fun layer(view: View, w: Int, h: Int, align: Int) {
            frame.addView(view, FrameLayout.LayoutParams(w, h, align))
        }
        picture = PhotoSurface(ctx, ::step, ::changedZoom).apply {
            isFocusable = true
            setOnClickListener {
                if (tv) toggleZoom() else {
                    val state = if (headerBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    headerBar.visibility = state
                    footerBar.visibility = state
                }
            }
        }
        layer(picture, MATCH, MATCH, Gravity.CENTER)
        spinner = ProgressBar(ctx)
        layer(spinner, dp(36), dp(36), Gravity.CENTER)
        retry = label(msg(R.string.retry_image), 15, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = ripple(hero, 20)
            isFocusable = true
            pad(17, 12)
            setOnClickListener { load() }
        }
        layer(retry, WRAP, WRAP, Gravity.CENTER)
        titleView = label("", 17, Color.WHITE, true).apply { singleLineEnd() }
        info = label("", 12, light).apply { singleLineEnd() }
        star = control(Glyph.STAR, msg(R.string.add_favorite)) {
            val ref = album.current.favorite() ?: return@control
            if (album.valid) {
                val add = ref !in favorites.snapshot()
                favorites.set(listOf(ref), add)
                showStar()
                toast(if (add) msg(R.string.favorite_added) else msg(R.string.favorite_removed))
            }
        }
        val incoming = album.current.incoming != null
        more = control(if (incoming) Glyph.DOWNLOAD else Glyph.OPEN,
            msg(if (incoming) R.string.incoming_save else R.string.open_with)) { external() }
        headerBar = row().apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(shade, 0x00102023))
            pad(14, 14)
            put(control(Glyph.BACK, msg(if (incoming) R.string.back else R.string.back_to_files)) { finish() }, 44, 44)
            flex(column().apply { put(titleView); put(info, top = 4) }, 12)
            put(star, 44, 44, left = 5)
            put(more, 44, 44, left = 6)
        }
        layer(headerBar, MATCH, WRAP, Gravity.TOP)
        previous = control(Glyph.BACK, msg(R.string.previous_image)) { step(-1) }
        next = control(Glyph.NEXT, msg(R.string.next_image)) { step(1) }
        zoomLabel = label("1.0×", 14, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            contentDescription = msg(R.string.fit_screen)
            background = ripple(hero, 21)
            isFocusable = true
            setOnClickListener { picture.zoomAt(1f) }
        }
        help = label("", 12, light).apply { gravity = Gravity.CENTER }
        footerBar = column().apply {
            gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(shade, 0x00102023))
            pad(4, 12)
            put(row().apply {
                put(previous, 42, 42)
                put(control(Glyph.MINUS, msg(R.string.zoom_out)) { picture.zoomAt(picture.zoom / 1.5f) }, 42, 42, left = 8)
                put(zoomLabel, 62, 42, left = 6)
                put(control(Glyph.PLUS, msg(R.string.zoom_in)) { picture.zoomAt(picture.zoom * 1.5f) }, 42, 42, left = 6)
                put(next, 42, 42, left = 8)
            }, WRAP)
            if (tv) put(help, top = 6)
        }
        layer(footerBar, MATCH, WRAP, Gravity.BOTTOM)
        if (tv) picture.post {
            if (picture.isAttachedToWindow && !picture.hasFocus() && !headerBar.hasFocus() && !footerBar.hasFocus())
                picture.requestFocusFromTouch()
        }
    }

    private fun changedZoom(value: Float) {
        zoomLabel.text = String.format(AppText.locale, "%.1f×", value)
        if (tv) help.text = if (value > 1f) msg(R.string.image_tv_pan)
            else msg(R.string.image_tv_hint)
    }

    private fun showStar() {
        val ref = album.current.favorite()
        val saved = ref != null && ref in favorites.snapshot()
        star.visibility = if (ref == null) View.GONE else View.VISIBLE
        star.starState(saved, if (saved) Color.rgb(255, 195, 74) else Color.WHITE)
        star.contentDescription = if (saved) msg(R.string.remove_favorite) else msg(R.string.add_favorite)
    }

    private fun external() {
        if (album.valid) previewAction(album.current)
        else toast(msg(R.string.connection_reopen))
    }

    private fun step(delta: Int) {
        val target = album.index + delta
        if (target !in album.files.indices) return
        album.index = target
        load()
    }

    private fun load() {
        val file = album.current
        val version = ++generation
        val signal = provider.begin(file)
        picture.photo = null
        picture.contentDescription = file.item.name
        titleView.text = file.item.name
        info.text = String.format(AppText.locale, "%d / %d    ·    %s", album.index + 1,
            album.files.size, formatSize(file.item.size))
        showStar()
        for ((control, enabled) in listOf(previous to (album.index > 0), next to (album.index < album.files.lastIndex))) {
            if (control.hasFocus() && !enabled) picture.requestFocus()
            control.isEnabled = enabled
            control.alpha = if (enabled) 1f else 0.4f
        }
        retry.visibility = View.GONE
        spinner.visibility = View.VISIBLE
        val app = applicationContext
        decoder.execute {
            fun valid() = version == generation && album.valid
            if (version != generation) return@execute
            val photo = runCatching { file.decodePhoto(app, signal, ::valid) }.getOrNull()
            handler.post {
                if (!valid() || isFinishing || isDestroyed) {
                    photo?.image?.recycle()
                    if (version == generation && !album.valid) finish()
                    return@post
                }
                spinner.visibility = View.GONE
                if (photo != null) {
                    picture.photo = photo
                    if (active) revealTools()
                    info.text = String.format("%s    ·    %s", info.text, photo.dimensions)
                } else {
                    headerBar.visibility = View.VISIBLE
                    footerBar.visibility = View.VISIBLE
                    retry.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun toggleZoom() {
        if (retry.visibility == View.VISIBLE) load()
        else picture.zoomAt(if (picture.zoom > 1f) 1f else 2f)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::picture.isInitialized) return super.dispatchKeyEvent(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        if (down) revealTools()
        val first = down && event.repeatCount == 0
        val key = event.keyCode
        if (key == KeyEvent.KEYCODE_MENU || key == KeyEvent.KEYCODE_BUTTON_Y) {
            if (first) external()
            return true
        }
        // A vertical press can transfer focus on DOWN. Keep its UP in the viewer even
        // when the newly focused toolbar button didn't receive the original DOWN.
        if (event.action == KeyEvent.ACTION_UP &&
            (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN)) return true
        if (picture.hasFocus()) {
            val zoomed = picture.zoom > 1f
            val stride = dp(72).toFloat()
            when (key) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> if (first) toggleZoom()
                KeyEvent.KEYCODE_DPAD_LEFT -> if (down) { if (zoomed) picture.pan(stride, 0f) else step(-1) }
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) { if (zoomed) picture.pan(-stride, 0f) else step(1) }
                KeyEvent.KEYCODE_DPAD_UP -> if (down) { if (zoomed) picture.pan(0f, stride) else more.requestFocus() }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (down) { if (zoomed) picture.pan(0f, -stride) else zoomLabel.requestFocus() }
                else -> return super.dispatchKeyEvent(event)
            }
            return true
        }
        if (down && (key == KeyEvent.KEYCODE_DPAD_UP && footerBar.hasFocus() ||
                key == KeyEvent.KEYCODE_DPAD_DOWN && headerBar.hasFocus())) return picture.requestFocus()
        return super.dispatchKeyEvent(event)
    }

    override fun back() {
        if (::picture.isInitialized && picture.zoom > 1f) picture.zoomAt(1f) else finish()
    }
}
