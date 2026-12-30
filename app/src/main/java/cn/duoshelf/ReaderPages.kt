package cn.duoshelf

import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.StaticLayout
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Break only at measured line starts. Carry blank lines with the preceding page.
 * A line taller than the viewport must still advance; the ScrollView lets it be panned. */
internal fun pageStarts(text: CharSequence, lines: Int, height: Int, start: (Int) -> Int,
                        top: (Int) -> Int, bottom: (Int) -> Int): IntArray {
    val result = ArrayList<Int>()
    result.add(0)
    var first = 0
    for (line in 1 until lines) {
        if (bottom(line) - top(first) <= height) continue
        val from = start(line)
        if (from <= result.last() || from >= text.length || text[from] == '\n') continue
        result.add(from)
        first = line
    }
    return result.toIntArray()
}

internal data class ReaderPosition(val offset: Int, val sheet: Int, val sheets: Int)

/** One bounded piece of a chapter at a time. Never store a bitmap, View or pixel offset in a bookmark. */
internal class ReaderPages(
    private val screen: Screen,
    private val content: ScrollView,
    private val body: LinearLayout,
    private val page: PreviewPage,
    private val heading: String,
    private val hit: IntRange?,
    private val valid: () -> Boolean,
    private val moved: (ReaderPosition) -> Unit
) {
    private val label: TextView = screen.ui.label("")
    private var art = emptyList<Pair<BookPicture, Bitmap>>()
    private var source: CharSequence = ""
    private var starts = intArrayOf(0)
    private var sheet = 0
    private var anchor = 0
    private var revision = 0
    private var scrolling = false
    private var positioned = false
    private var ready = false
    private var loaded = false
    private var style = ReaderStyle()

    fun open(book: ReadingBook, settings: ReaderStyle, offset: Int, alive: () -> Boolean) {
        style = settings
        anchor = offset
        body.put(label)
        content.setOnScrollChangeListener { _, _, y, _, _ ->
            if (!valid() || !scrolling || !positioned || !ready) return@setOnScrollChangeListener
            val layout = label.layout ?: return@setOnScrollChangeListener
            // scrollY and the restored line top share the same inset. Subtracting it on
            // each reopen slowly moves the bookmark toward the beginning of the book.
            val line = layout.getLineForVertical(y.coerceAtLeast(0))
            anchor = layout.getLineStart(line)
            sheet = if (y > 0 && !content.canScrollVertically(1)) starts.lastIndex else locate(anchor)
            notifyPosition()
        }
        content.post {
            if (!valid()) return@post
            if (page.pictures.isEmpty()) {
                loaded = true
                layout()
            } else {
                val width = textWidth()
                screen.async({ book.illustrations(page, width, alive) }) { result ->
                    if (!valid()) return@async
                    art = result.getOrDefault(emptyList())
                    loaded = true
                    layout()
                }
            }
        }
    }

    private fun textWidth(): Int {
        val margin = maxOf(screen.dp(if (screen.wide) 28 else 13), (content.width - screen.dp(680)) / 2)
        return (content.width - margin * 2).coerceAtLeast(1)
    }

    fun restyle(settings: ReaderStyle) {
        style = settings
        layout()
    }

    fun layout() {
        if (!loaded || !valid() || content.width <= 0 || content.height <= 0) return
        val width = textWidth()
        val margin = (content.width - width) / 2
        val vertical = minOf(screen.dp(12), content.height / 12)
        val height = (content.height - vertical * 2).coerceAtLeast(1)
        body.setPadding(margin, vertical, content.width - width - margin, vertical)
        val colors = screen.palette(style.paper)
        scrolling = style.scroll
        positioned = false
        label.apply {
            typeface = if (style.serif) Typeface.SERIF else Typeface.SANS_SERIF
            textSize = style.font.toFloat()
            setTextColor(colors.ink)
            gravity = Gravity.TOP or Gravity.START
            setLineSpacing(textSize * listOf(.12f, .32f, .54f)[style.spacing], 1f)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
            }
            hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
            if (!screen.tv) setTextIsSelectable(true)
        }
        val text = SpannableString(page.text)
        if (heading.isNotBlank() && page.text.startsWith(heading)) {
            text.setSpan(StyleSpan(Typeface.BOLD), 0, heading.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(RelativeSizeSpan(1.2f), 0, heading.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (hit != null) {
            text.setSpan(BackgroundColorSpan(0xffffd477.toInt()), hit.first, hit.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(ForegroundColorSpan(0xff352800.toInt()), hit.first, hit.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val onlyImage = text.trim().length <= page.pictures.sumOf { it.end - it.start + 2 }
        val ratio = if (onlyImage) .87f else if (screen.tv && screen.wide) .40f else .52f
        source = label.withPictures(text, art, width, (height * ratio).toInt().coerceAtLeast(1))
        val layout = StaticLayout.Builder.obtain(source, 0, source.length, label.paint, width)
            .setBreakStrategy(label.breakStrategy).setHyphenationFrequency(label.hyphenationFrequency)
            .setIncludePad(label.includeFontPadding).setLineSpacing(label.lineSpacingExtra, label.lineSpacingMultiplier)
            .apply {
                // TextView counts taller glyphs from fallback fonts (e.g. Chinese in a serif
                // paragraph). StaticLayout defaults to ignoring them and can clip the last line.
                if (android.os.Build.VERSION.SDK_INT >= 28) setUseLineSpacingFromFallbacks(label.isFallbackLineSpacing)
                if (android.os.Build.VERSION.SDK_INT >= 35) setMinimumFontMetrics(label.minimumFontMetrics)
            }.build()
        starts = pageStarts(source, layout.lineCount, height, layout::getLineStart, layout::getLineTop) {
            layout.getLineBottom(it)
        }
        if (anchor == Int.MAX_VALUE) anchor = starts.last()
        anchor = anchor.coerceIn(0, (source.length - 1).coerceAtLeast(0))
        sheet = locate(anchor)
        ready = true
        show()
    }

    private fun locate(offset: Int) = starts.binarySearch(offset).let { if (it >= 0) it else -it - 2 }.coerceAtLeast(0)

    fun turn(delta: Int): Boolean {
        if (!ready || !valid()) return true
        val target = sheet + delta
        if (target !in starts.indices) return false
        sheet = target
        anchor = starts[sheet]
        show()
        return true
    }

    private fun show() {
        val pass = ++revision
        positioned = false
        val first = starts[sheet]
        val end = starts.getOrNull(sheet + 1) ?: source.length
        if (scrolling) label.text = source else {
            // Newlines at a page boundary would otherwise create an extra empty line in the TextView.
            var stop = end
            while (stop > first + 1 && source[stop - 1] == '\n') stop--
            label.text = source.subSequence(first, stop)
        }
        content.scrollTo(0, 0)
        notifyPosition()
        if (!scrolling) return
        // A newly attached text view may not have a layout yet when a posted task runs.
        content.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                content.viewTreeObserver.removeOnPreDrawListener(this)
                if (!valid() || revision != pass) return true
                val layout = label.layout ?: return true
                content.scrollTo(0, layout.getLineTop(layout.getLineForOffset(anchor)))
                positioned = true
                return true
            }
        })
    }

    private fun notifyPosition() = moved(ReaderPosition(anchor, sheet, starts.size))
}
