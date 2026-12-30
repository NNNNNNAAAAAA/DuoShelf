package cn.duoshelf

import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.widget.LinearLayout
import android.widget.TextView

internal class PageColors(val paper: Int, val ink: Int, val soft: Int, val accent: Int, val night: Boolean) {
    val rule get() = (ink and 0xffffff) or 0x23000000
}

internal fun Screen.palette(paper: Paper): PageColors {
    fun colors(paperColor: String, ink: String, muted: String, accent: String, dark: Boolean = false) =
        PageColors(Color.parseColor(paperColor), Color.parseColor(ink), Color.parseColor(muted),
            Color.parseColor(accent), dark)
    return when (paper) {
        Paper.DAY -> colors("#FBFCFB", "#1C292B", "#536A70", "#00685D")
        Paper.SEPIA -> colors("#F6EEDB", "#3B3226", "#776448", "#895424")
        Paper.NIGHT -> colors("#13191E", "#CDD4D9", "#94A6B0", "#8AD4BD", true)
        Paper.SYSTEM -> palette(if (ui.dark) Paper.NIGHT else Paper.DAY)
    }
}

@Suppress("DEPRECATION")
internal fun Screen.colorReader(colors: PageColors, panel: LinearLayout, controls: List<View>) {
    frame.setBackgroundColor(colors.paper)
    panel.setBackgroundColor(colors.paper)
    if (Build.VERSION.SDK_INT >= 30) {
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (colors.night) 0 else mask, mask)
    } else {
        val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
            (if (Build.VERSION.SDK_INT >= 27) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
        val decor = window.decorView
        decor.systemUiVisibility = if (colors.night) decor.systemUiVisibility and mask.inv()
            else decor.systemUiVisibility or mask
        window.statusBarColor = colors.paper
        if (Build.VERSION.SDK_INT >= 27) window.navigationBarColor = colors.paper
    }
    for (view in controls) {
        when (view) {
            is Symbol -> view.setGlyphColor(colors.ink)
            is TextView -> view.setTextColor(colors.accent)
        }
        view.background = ui.ripple(Color.TRANSPARENT, 12, colors.accent)
    }
}

/** Live controls, with a focusable target per choice for a remote control. */
internal fun Screen.readerSettings(initial: ReaderStyle, encoding: (() -> Unit)?, changed: (ReaderStyle) -> Unit) {
    val dialog = Actions(this, msg(R.string.reader_settings))
    val panel = dialog.root
    var style = initial
    val refresh = ArrayList<() -> Unit>()
    fun update(next: ReaderStyle) {
        if (next == style) return
        style = next
        refresh.forEach { it() }
        changed(style)
    }
    fun LinearLayout.caption(id: Int) = put(ui.label(msg(id), 13, ui.muted, true).apply { pad(8, 2) }, top = 9)
    fun options(title: Int, ids: List<Int>, selected: () -> Int, choose: (Int) -> Unit) {
        panel.caption(title)
        val group = ui.row()
        ids.forEachIndexed { index, id ->
            val choice = ui.link(msg(id)) { choose(index) }.apply {
                contentDescription = msg(if (id == R.string.reader_system) R.string.follow_system else id)
                pad(3, 4)
                fitCaption(10)
                minHeight = dp(44)
            }
            refresh.add {
                val active = index == selected()
                choice.isSelected = active
                choice.setTextColor(if (active) ui.onPrimary else ui.ink)
                choice.background = ui.ripple(if (active) ui.primary else ui.bg, 12)
            }
            group.flex(choice, if (index == 0) 0 else 4)
        }
        panel.put(group, top = 5)
    }
    val size = ui.label("", 17, ui.ink, true).apply { gravity = Gravity.CENTER }
    val numbers = java.text.NumberFormat.getIntegerInstance(AppText.locale)
    refresh.add { size.text = numbers.format(style.font) }
    panel.put(ui.row().apply {
        flex(ui.label(msg(R.string.reader_size), 15, ui.ink, true).apply { pad(8, 0) })
        put(ui.iconButton(Glyph.MINUS, msg(R.string.font_smaller)) {
            update(style.copy(font = (style.font - 1).coerceAtLeast(12)))
        }, 44, 44)
        put(size, 48, 44)
        put(ui.iconButton(Glyph.PLUS, msg(R.string.font_larger)) {
            update(style.copy(font = (style.font + 1).coerceAtMost(32)))
        }, 44, 44)
    })
    options(R.string.reader_paper, listOf(R.string.reader_system, R.string.reader_day, R.string.reader_sepia,
        R.string.reader_night), { style.paper.ordinal }) { update(style.copy(paper = Paper.entries[it])) }
    options(R.string.reader_spacing, listOf(R.string.reader_compact, R.string.reader_normal, R.string.reader_relaxed),
        { style.spacing }) { update(style.copy(spacing = it)) }
    options(R.string.reader_font, listOf(R.string.reader_sans, R.string.reader_serif),
        { if (style.serif) 1 else 0 }) { update(style.copy(serif = it == 1)) }
    options(R.string.reader_motion, listOf(R.string.reader_paged, R.string.reader_scroll),
        { if (style.scroll) 1 else 0 }) { update(style.copy(scroll = it == 1)) }
    if (encoding != null) dialog.option(Glyph.FILE, msg(R.string.select_encoding), action = encoding)
    panel.put(ui.row().apply {
        flex(ui.link(msg(R.string.reader_reset)) { update(ReaderStyle()) }.apply { fitCaption() })
        flex(ui.button(msg(R.string.close)) { dialog.done() }.apply { fitCaption() }, 8)
    }, top = 10)
    refresh.forEach { it() }
    dialog.show()
}
