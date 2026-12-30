package cn.duoshelf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF

/** While the user is moving the page draw the base bitmap, then sharpen just the visible area. */
internal class PdfDetail(private val surface: PhotoSurface, private val sharpen: (PdfSlice) -> Unit) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var area: PdfSlice? = null
    private var image: Bitmap? = null
    val showing get() = image != null
    private val request = Runnable { area?.let(sharpen) }

    init { surface.overlay = ::draw }

    fun clear() {
        area = null
        image = null
        surface.removeCallbacks(request)
    }

    fun accept(slice: PdfSlice, bitmap: Bitmap) {
        if (slice == area) {
            image = bitmap
            surface.invalidate()
        } else bitmap.recycle()
    }

    private fun draw(canvas: Canvas, x: Float, y: Float, w: Float, h: Float) {
        if (surface.zoom <= 1.01f) {
            if (area != null) clear()
            return
        }
        val slice = PdfSlice.visible(x, y, w, h, surface.width, surface.height)
        if (area != slice) {
            clear()
            area = slice
            if (slice != null) surface.postDelayed(request, 130)
        }
        val tile = image ?: return
        if (slice != null) canvas.drawBitmap(tile, null, RectF(x + slice.left * w, y + slice.top * h,
            x + slice.right * w, y + slice.bottom * h), paint)
    }
}
