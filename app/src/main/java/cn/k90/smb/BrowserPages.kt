package cn.k90.smb

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.TextWatcher
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import java.io.File

internal fun EditText.watch(change: (String) -> Unit) {
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) { change(s.toString()) }
    })
}

internal fun View.press(action: () -> Unit) {
    isFocusable = true
    setOnClickListener { action() }
}

internal fun Ui.token(glyph: Glyph, tint: Int = accent) = icon(glyph, tint).apply {
    background = shape(tint(tint), 14)
}

internal fun Ui.actionRow(glyph: Glyph, title: String, subtitle: String = "", color: Int = accent,
                          next: Boolean = true, action: () -> Unit) = row().apply {
    minimumHeight = ctx.dp(if (subtitle.isEmpty()) 54 else 68)
    background = ripple(Color.TRANSPARENT, 15)
    pad(12, 9)
    put(token(glyph, color), 39, 39)
    flex(column().apply {
        put(label(title, 15, if (color == error) color else ink, true).apply { singleLineEnd() })
        if (subtitle.isNotBlank()) put(label(subtitle, 12, muted).apply { singleLineEnd() }, top = 4)
    }, 11)
    if (next) put(icon(Glyph.NEXT, muted), 18, 18, left = 5)
    press(action)
}

internal class Actions(private val screen: Screen, title: String) {
    private val ui = screen.ui
    private val dialog = Dialog(screen)
    val root = ui.column().apply {
        background = ui.shape(ui.card, 24)
        pad(12, 12)
        put(ui.row().apply {
            flex(ui.label(title, 19, ui.ink, true).apply { pad(9, 6); maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
            put(ui.iconButton(Glyph.CLOSE, "关闭") { dialog.dismiss() }, 44, 44)
        }, top = 2)
        gap(5)
    }
    fun option(icon: Glyph, title: String, subtitle: String = "", color: Int = ui.accent, action: () -> Unit) {
        root.put(ui.actionRow(icon, title, subtitle, color, false) { dialog.dismiss(); action() })
    }
    fun divider() { root.put(View(screen).apply { setBackgroundColor(ui.line) }, h = 1, top = 5); root.gap(5) }
    fun done() { dialog.dismiss() }
    fun onDismiss(action: () -> Unit) { dialog.setOnDismissListener { action() } }
    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = ScrollView(screen).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        dialog.setContentView(view)
        val window = dialog.window!!
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setGravity(if (screen.wide) Gravity.CENTER else Gravity.BOTTOM)
        window.setDimAmount(.38f)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        fun fit() {
            val width = minOf(screen.dp(490), (screen.frame.width.takeIf { it > 0 }
                ?: screen.resources.displayMetrics.widthPixels) - screen.dp(22)).coerceAtLeast(1)
            val gravity = if (screen.wide) Gravity.CENTER else Gravity.BOTTOM
            if (window.attributes.gravity != gravity) window.setGravity(gravity)
            if (window.attributes.width != width) window.setLayout(width, WRAP)
        }
        fit()
        val resize = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (dialog.isShowing) fit() }
        screen.frame.addOnLayoutChangeListener(resize)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                screen.frame.removeOnLayoutChangeListener(resize)
            }
        })
    }
}

internal fun Screen.actions(title: String, build: Actions.() -> Unit) = Actions(this, title).apply(build).show()

internal fun MainActivity.title(place: Place) = when (place) {
    Place.Home -> "首页"
    Place.Transfers -> "传输中心"
    Place.NetworkHome -> "远程连接"
    Place.Favorites -> "我的收藏"
    Place.Bin -> "回收站"
    is Place.Device -> volumes().find { it.root == place.folder }?.name ?: place.folder.name
    is Place.Share -> if (place.path.isEmpty() && book.profile(place.id)?.isSmb == false)
        book.profile(place.id)?.name.orEmpty() else place.path.substringAfterLast('\\').ifBlank { place.share.ifBlank { book.profile(place.id)?.name ?: "共享" } }
    is Place.Kind -> place.type.title
}

internal fun MainActivity.symbol(place: Place) = when (place) {
    Place.Home -> Glyph.HOME
    Place.NetworkHome, is Place.Share -> Glyph.SERVER
    Place.Transfers -> Glyph.TASKS
    Place.Favorites -> Glyph.STAR
    Place.Bin -> Glyph.TRASH
    is Place.Kind -> place.type.icon
    is Place.Device -> Glyph.DRIVE
}

internal fun MainActivity.tabBar(): View = with(ui) {
    val row = row().apply { pad(12, 5) }
    for (tab in workspace.tabs) {
        val active = tab == workspace.current
        row.put(row().apply {
            background = ripple(if (active) mint else card, 12)
            minimumHeight = dp(42)
            pad(12, 5)
            put(icon(symbol(tab.at), if (active) accent else muted), 17, 17)
            put(label(title(tab.at), 13, if (active) accent else muted, true).apply {
                maxWidth = dp(120)
                singleLineEnd()
            }, WRAP, left = 6)
            press { workspace.select(tab); refresh(tab) }
            setOnLongClickListener { workspace.close(tab); render(); true }
        }, WRAP, left = 5)
    }
    row.put(iconButton(Glyph.PLUS, "新建标签") { workspace.newTab(); render() }, 42, 42, left = 6)
    HorizontalScrollView(this@tabBar).apply {
        isHorizontalScrollBarEnabled = false
        addView(row)
        post { smoothScrollTo(maxOf(0, row.getChildAt(workspace.tabs.indexOf(workspace.current).coerceAtLeast(0))?.left?.minus(dp(60)) ?: 0), 0) }
    }
}

internal fun MainActivity.showWindows() = actions("窗口管理") {
    option(Glyph.PLUS, "新建标签", "独立浏览其他目录") { workspace.newTab(); render() }
    option(Glyph.SPLIT, if (workspace.pair == null) "开启双栏" else "收起双栏",
        if (wide) "左右两个窗口" else "竖屏上下排列，横屏左右排列") { workspace.dual(); refreshAll() }
    option(Glyph.OPEN, "新系统窗口", "由 Android 管理独立任务和分屏") { newSystemWindow() }
    divider()
    for ((index, tab) in workspace.tabs.withIndex()) {
        val selected = workspace.current == tab
        root.put(ui.row().apply {
            flex(ui.actionRow(if (selected) Glyph.CHECK else symbol(tab.at), title(tab.at),
                "标签 " + (index + 1) + if (selected) "   ·   当前" else "", if (selected) ui.accent else ui.muted, false) {
                done()
                workspace.select(tab)
                refresh(tab)
            })
            put(ui.iconButton(Glyph.CLOSE, "关闭标签 " + (index + 1)) {
                done()
                workspace.close(tab)
                refreshAll()
            }, 45, 45)
        })
    }
}

internal fun MainActivity.windowButton(tab: Tab) = with(ui) {
    iconButton(Glyph.TABS, "窗口管理 · " + workspace.tabs.size) {
        workspace.select(tab)
        showWindows()
    }
}

internal fun MainActivity.header(tab: Tab, title: String, back: Boolean = false, extra: View? = null,
                                 favorite: View? = null) = with(ui) {
    row().apply {
        if (back) put(iconButton(Glyph.BACK, "返回") { workspace.select(tab); back() }, 43, 43)
        flex(label(title, if (workspace.pair != null) 21 else 25, ink, true).apply {
            singleLineEnd()
            if (workspace.pair != null) {
                setTextColor(if (tab == workspace.current) accent else muted)
                background = ripple(Color.TRANSPARENT, 12)
                minHeight = dp(44)
                press { workspace.select(tab); render() }
            }
        }, if (back) 10 else 1)
        if (favorite != null) put(favorite, 43, 43, left = 4)
        if (extra != null) put(extra, 43, 43, left = 6)
        put(windowButton(tab), 43, 43, left = 7)
    }
}

private data class Nav(val icon: Glyph, val name: String, val destination: Place)

private fun MainActivity.links() = listOf(Nav(Glyph.HOME, "首页", Place.Home),
    Nav(Glyph.DRIVE, "本机", Place.Device(primaryRoot)), Nav(Glyph.SERVER, "远程", Place.NetworkHome),
    Nav(Glyph.TASKS, "传输", Place.Transfers))

private fun MainActivity.selected(place: Place): Boolean {
    val at = workspace.current.at
    return at == place || at is Place.Share && place == Place.NetworkHome ||
        (at is Place.Device || at is Place.Kind) && place is Place.Device
}

internal fun MainActivity.bottomBar() = with(ui) {
    row().apply {
        setBackgroundColor(card)
        pad(8, 4)
        for ((ico, name, target) in links()) {
            val selected = selected(target)
            val color = if (selected) accent else muted
            flex(column().apply {
                gravity = Gravity.CENTER
                pad(2, 4)
                background = ripple(Color.TRANSPARENT, 14)
                put(icon(ico, color).apply {
                    if (selected) background = shape(mint, 14)
                }, 56, 29)
                put(label(name, 12, color, selected), WRAP, top = 3)
                press { go(workspace.current, target) }
            })
        }
    }
}

internal fun MainActivity.sidebar() = with(ui) {
    val large = largeSidebar
    scroll(column().apply {
        pad(9, 18)
        setBackgroundColor(card)
        put(label(if (large) "双栖文件" else "双栖", 21, accent, true).apply { pad(11, 6) })
        gap(13)
        val items = links() + listOf(Nav(Glyph.STAR, "收藏", Place.Favorites), Nav(Glyph.TRASH, "回收站", Place.Bin))
        for ((ico, name, target) in items) {
            val selected = selected(target)
            val color = if (selected) accent else muted
            put(row().apply {
                minimumHeight = dp(50)
                pad(if (large) 15 else 9, 7)
                background = ripple(if (selected) mint else Color.TRANSPARENT, 15)
                put(icon(ico, color), 20, 20)
                flex(label(name, if (large) 16 else 14, color, selected), if (large) 13 else 7)
                press { go(workspace.current, target) }
            }, top = 5)
        }
        put(link("窗口管理") { showWindows() }, top = 15)
    })
}
