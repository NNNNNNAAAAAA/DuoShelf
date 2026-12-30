package cn.duoshelf

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.style.AlignmentSpan
import android.text.style.ImageSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

/** A virtualised chapter list keeps the chooser small even for very long books. */
internal fun Screen.chapterPicker(book: ReadingBook, selected: Int, choose: (Int) -> Unit): Dialog = with(ui) {
    val dialog = Dialog(this@chapterPicker)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val panel = column().apply { pad(14); background = shape(card, 22) }
    panel.put(row().apply {
        flex(label(msg(R.string.chapter_list), 19, ink, true).apply { pad(8, 2) })
        put(iconButton(Glyph.CLOSE, msg(R.string.close)) { dialog.dismiss() }, 44, 44)
    })
    val field = input(msg(R.string.filter_chapters), placeholder = msg(R.string.chapter_query))
    panel.put(field, top = 8)
    val all = book.chapters.indices.toList()
    var shown = all
    val choices = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = getItem(position).toLong()
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val view = recycled as? TextView ?: label("", 16).apply {
                pad(14, 14)
                minHeight = dp(52)
                singleLineEnd()
            }
            val index = getItem(position)
            val chosen = index == selected
            view.text = getString(R.string.chapter_label, index + 1, book.chapters[index].label)
            view.setTextColor(if (chosen) accent else ink)
            view.background = ripple(if (chosen) mint else Color.TRANSPARENT, 12)
            return view
        }
    }
    val list = ListView(ctx).apply {
        adapter = choices
        divider = null
        selector = ripple(Color.TRANSPARENT, 12)
        setDrawSelectorOnTop(true)
        setOnItemClickListener { _, _, position, _ ->
            val index = choices.getItem(position)
            dialog.dismiss()
            choose(index)
        }
    }
    val empty = label(msg(R.string.no_chapters), 14, muted).apply { gravity = Gravity.CENTER }
    panel.put(FrameLayout(ctx).apply {
        addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(empty, FrameLayout.LayoutParams(MATCH, MATCH))
    }, MATCH, 0, 1f, 9)
    list.emptyView = empty
    field.watch { typed ->
        val query = typed.trim()
        val number = query.toIntOrNull()
        shown = when {
            query.isEmpty() -> all
            number != null && number in 1..all.size -> listOf(number - 1)
            else -> all.filter { book.chapters[it].label.contains(query, true) }
        }
        choices.notifyDataSetChanged()
        list.setSelection(0)
    }
    dialog.setContentView(panel)
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        setGravity(if (wide) Gravity.CENTER else Gravity.BOTTOM)
    }
    dialog.show()
    dialog.window?.setLayout(minOf(dp(500), (frame.width - dp(20)).coerceAtLeast(1)),
        minOf(dp(600), (frame.height * .84f).toInt().coerceAtLeast(1)))
    list.post {
        if (tv) list.requestFocusFromTouch()
        list.setSelectionFromTop(selected, list.height / 3)
    }
    dialog
}

/** Decode the visible page only. Do not retain image buffers in the activity's saved state. */
internal fun ReadingBook.illustrations(page: PreviewPage, width: Int, valid: () -> Boolean): List<Pair<BookPicture, Bitmap>> {
    var remaining = min(3L * MIB, Runtime.getRuntime().maxMemory() / 48)
    val images = ArrayList<Pair<BookPicture, Bitmap>>()
    pictures(page, valid) { part, bytes ->
        if (remaining < 16 * KIB) return@pictures
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth < 1 || bounds.outHeight < 1) return@pictures
        var sample = previewSample(bounds.outWidth, bounds.outHeight, remaining * 32)
        while (bounds.outWidth / sample > width * 2 || maxOf(bounds.outWidth, bounds.outHeight) / sample > 3072)
            sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@pictures
        val pixels = bitmap.width.toLong() * bitmap.height
        if (pixels > remaining) bitmap.recycle() else {
            remaining -= pixels
            images.add(part to bitmap)
        }
    }
    return images
}

internal fun TextView.withPictures(text: CharSequence, images: List<Pair<BookPicture, Bitmap>>,
                                   width: Int, height: Int): CharSequence {
    if (images.isEmpty()) return text
    val value = SpannableString(text)
    for ((part, bitmap) in images) {
        val scale = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height, 2f)
        val drawable = BitmapDrawable(resources, bitmap).apply {
            setBounds(0, 0, (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                (bitmap.height * scale).roundToInt().coerceAtLeast(1))
        }
        value.setSpan(ImageSpan(drawable), part.start, part.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        value.setSpan(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER), part.start, part.end,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return value
}
