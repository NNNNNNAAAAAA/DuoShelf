package cn.duoshelf

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.util.concurrent.Executors

abstract class Screen : Activity() {
    internal lateinit var ui: Ui
    internal val store by lazy { DownloadStore(this) }
    internal val book by lazy { Connections(this) }
    internal val handler = Handler(Looper.getMainLooper())
    internal val frame by lazy { FrameLayout(this) }
    internal val tv get() = (applicationContext as? PrivateStorage)?.takeIf { it.privateVolume != null }?.television
        ?: (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback"))
    internal val wide get() = resources.configuration.let {
        it.screenWidthDp >= 720 || (it.screenWidthDp >= 620 && (tv || it.orientation == Configuration.ORIENTATION_LANDSCAPE))
    }
    internal var active = false

    companion object {
        internal val background = Executors.newFixedThreadPool(4)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Languages.localized(newBase))
    }

    override fun onDestroy() {
        Languages.unregister(this)
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Languages.register(this)
        ui = Ui(this)
        frame.setBackgroundColor(ui.bg)
        setContentView(frame)
        if (tv && Build.VERSION.SDK_INT < 30) frame.pad(20)
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT in 27..29 && !ui.dark) {
            window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        } else if (Build.VERSION.SDK_INT == 26) {
            window.navigationBarColor = ui.hero
        }
        if (Build.VERSION.SDK_INT >= 30) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (ui.dark) 0 else mask, mask)
            frame.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val margin = if (tv) dp(20) else 0
                view.setPadding(bars.left + margin, bars.top + margin, bars.right + margin, bars.bottom + margin)
                insets
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        }
    }

    override fun onStart() { super.onStart(); active = true }
    override fun onStop() { active = false; super.onStop() }

    // Only the pre-33 fallback. New systems use OnBackInvokedDispatcher above.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("For Android 10–12")
    override fun onBackPressed() = back()
    internal abstract fun back()

    internal fun <T> async(task: () -> T, done: (Result<T>) -> Unit) {
        background.execute {
            val result = runCatching(task)
            handler.post { if (!isDestroyed && !isFinishing) done(result) }
        }
    }

    internal fun confirm(title: String, message: String, accept: String, action: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setNegativeButton(msg(R.string.cancel), null)
            .setPositiveButton(accept) { _, _ -> action() }.show()
    }

    internal fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(frame.windowToken, 0)
    }
    internal fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    internal fun display(view: View, compact: Boolean = false) {
        frame.removeAllViews()
        val width = if (compact && resources.configuration.screenWidthDp > 650) dp(650) else MATCH
        frame.addView(view, FrameLayout.LayoutParams(width, MATCH, Gravity.CENTER_HORIZONTAL))
    }

    internal fun scroll(content: LinearLayout) = ScrollView(this).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        addView(content, FrameLayout.LayoutParams(MATCH, WRAP))
    }
    internal fun page() = ui.column().apply { pad(18, 12) }
    internal fun heading(title: String, subtitle: String = "", goBack: () -> Unit = ::back) = with(ui) {
        row().apply {
            put(iconButton(Glyph.BACK, msg(R.string.back), goBack), 46, 46)
            flex(column().apply {
                put(label(title, 23, ink, true))
                if (subtitle.isNotBlank()) put(label(subtitle, 12, muted).apply { singleLineEnd() }, top = 4)
            }, 12)
        }
    }
}
