package cn.duoshelf

import android.view.Gravity
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Retain the reader's choices across resize, never the WebView or its Activity. */
internal class HtmlState(var page: Boolean, val markdown: Boolean) {
    var zoom = 100
    var x = 0
    var y = 0
    var query = ""
}

/** Shared by HTML and Markdown. Opening source directly does not initialize WebView. */
internal class HtmlPane(private val screen: Screen, private val state: HtmlState, private val switch: (Boolean) -> Unit) {
    private val ui = screen.ui
    private val page = ui.link(msg(if (state.markdown) R.string.markdown_layout else R.string.html_page)) { switch(true) }
    private val source = ui.link(msg(R.string.html_source)) { switch(false) }
    private val host = FrameLayout(screen).apply {
        background = ui.shape(ui.card, 15)
        clipToOutline = true
        visibility = View.GONE
    }
    private var web: WebView? = null
    private var searched = false
    val current get() = web?.takeIf { host.visibility == View.VISIBLE }
    val alternative get() = if (state.page) source else page
    val scale get() = state.zoom.toString() + "%"
    val query get() = state.query

    fun attach(root: LinearLayout) {
        root.put(ui.row().apply {
            for (choice in listOf(page, source)) {
                choice.fitCaption()
                put(choice, 0, 44, 1f, left = if (choice == page) 0 else 4)
            }
            put(ui.label(msg(R.string.html_offline), 12, ui.muted).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                fitCaption()
            }, 0, 44, 1.5f, left = 6)
        }, top = 7)
        root.put(host, MATCH, 0, 1f, 9)
        updateButtons(false)
    }

    private fun updateButtons(ready: Boolean) {
        for (choice in listOf(page, source)) {
            val selected = (choice == page) == state.page
            choice.isEnabled = ready
            choice.isSelected = selected
            choice.setTextColor(if (selected) ui.onPrimary else ui.accent)
            choice.background = ui.ripple(if (selected) ui.primary else ui.card, 12)
        }
    }

    fun show(html: String?): Boolean {
        if (html == null) {
            // A document beyond the parser's complexity limit is still readable as source.
            if (state.page) fallback()
            updateButtons(true)
            page.isEnabled = false
            return false
        }
        if (state.page && web == null) {
            try {
                check(WebView.getCurrentWebViewPackage() != null)
                val view = WebView(screen)
                web = view
                configure(view)
                host.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
                view.loadDataWithBaseURL(HtmlPreview.BASE, html, "text/html", null, HtmlPreview.BASE)
            } catch (_: RuntimeException) {
                fallback()
            } catch (_: LinkageError) {
                fallback()
            }
        }
        updateButtons(true)
        host.visibility = if (state.page) View.VISIBLE else View.GONE
        if (state.page) web?.onResume() else web?.onPause()
        return state.page
    }

    private fun fallback() {
        dispose()
        state.page = false
        screen.toast(msg(R.string.html_fallback))
    }

    @Suppress("DEPRECATION")
    private fun configure(view: WebView) = with(view) {
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isFocusable = true
        isFocusableInTouchMode = true
        settings.apply {
            javaScriptEnabled = false
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            blockNetworkLoads = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
            setGeolocationEnabled(false)
            setSupportMultipleWindows(true) // No WebChromeClient: refuse new windows.
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = state.zoom
        }
        setDownloadListener { _, _, _, _, _ -> }
        setFindListener { _, count, done ->
            if (done && searched && count == 0 && current === view) screen.toast(msg(R.string.text_not_found))
        }
        webViewClient = object : WebViewClient() {
            private val initialDocument = AtomicBoolean(true)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // loadDataWithBaseURL may report its own in-memory document as a data: request.
                // No subsequent main-frame loads are allowed, even if they also use data:.
                if (request.url.scheme == "data" && (!request.isForMainFrame || initialDocument.getAndSet(false))) return null
                return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(),
                    ByteArrayInputStream(ByteArray(0)))
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) view.post { failed(view) }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                initialDocument.set(false)
                if (web !== view || state.x == 0 && state.y == 0) return
                view.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (web === view) view.scrollTo(state.x, state.y)
                    }
                })
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                failed(view)
                return true
            }
        }
    }

    private fun failed(view: WebView) {
        if (web !== view) return
        val visible = current != null
        dispose()
        if (visible && !screen.isFinishing && !screen.isDestroyed) {
            screen.toast(msg(R.string.html_fallback))
            switch(false)
        }
    }

    fun zoom(delta: Int) {
        state.zoom = (state.zoom + delta * 5).coerceIn(50, 250)
        current?.settings?.textZoom = state.zoom
    }

    fun find(value: String) {
        val view = current ?: return
        if (searched && state.query == value) view.findNext(true)
        else {
            state.query = value
            searched = true
            view.findAllAsync(value)
        }
    }

    fun remember() {
        web?.let { state.x = it.scrollX; state.y = it.scrollY }
    }

    fun dispose() {
        val view = web ?: return
        web = null
        searched = false
        host.visibility = View.GONE
        host.removeView(view)
        view.destroy()
    }
}
