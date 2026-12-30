package cn.duoshelf

import android.content.Context
import android.view.ViewGroup
import android.widget.Button
import kotlin.math.ceil

/** Keep translated commands intact on narrow panes and when the system font is enlarged. */
internal class SelectionButtons(context: Context, private val commands: List<Button>) : ViewGroup(context) {
    private val gap = context.dp(7)
    private var columns = commands.size

    init {
        commands.forEach { addView(it) }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val preferred = commands.map { button ->
            val text = ceil(button.paint.measureText(button.text.toString())).toInt()
            (text + button.paddingLeft + button.paddingRight + context.dp(4)).coerceAtLeast(context.dp(48))
        }
        val spare = width - gap * (commands.size - 1) - preferred.sum()
        columns = if (spare < 0 && commands.size > 2) 2 else commands.size
        val rows = (commands.size + columns - 1) / columns
        var rowHeight = 0
        commands.forEachIndexed { index, button ->
            val size = if (spare >= 0) preferred[index] + spare / columns else (width - (columns - 1) * gap) / columns
            button.measure(MeasureSpec.makeMeasureSpec(size.coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            rowHeight = maxOf(rowHeight, button.measuredHeight)
        }
        setMeasuredDimension(width, resolveSize(rowHeight * rows + gap * (rows - 1), heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val rows = (commands.size + columns - 1) / columns
        val rowHeight = (height - gap * (rows - 1)) / rows
        var x = 0
        commands.forEachIndexed { index, button ->
            if (index % columns == 0) x = 0
            val y = index / columns * (rowHeight + gap)
            val end = if (index % columns == columns - 1 || index == commands.lastIndex) width else x + button.measuredWidth
            button.layout(x, y, end, y + rowHeight)
            x = end + gap
        }
    }
}
