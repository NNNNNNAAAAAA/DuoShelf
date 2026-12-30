package cn.duoshelf

import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Fractions of the original page. A detail pass paints only the visible area. */
internal data class PdfSlice(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    init { require(left >= 0f && top >= 0f && left < right && top < bottom && right <= 1f && bottom <= 1f) }

    fun dimensions(pageWidth: Int, pageHeight: Int, viewWidth: Int, viewHeight: Int, maxPixels: Int): Pair<Int, Int> {
        require(pageWidth > 0 && pageHeight > 0 && viewWidth > 0 && viewHeight > 0)
        val w = pageWidth.toDouble() * (right - left)
        val h = pageHeight.toDouble() * (bottom - top)
        val pixels = maxPixels.coerceIn(1, MAX_PIXELS)
        val scale = minOf(viewWidth / w, viewHeight / h, EDGE / maxOf(w, h), sqrt(pixels / (w * h)))
        val width = (w * scale).roundToInt().coerceIn(1, min(EDGE, pixels))
        val height = (h * scale).roundToInt().coerceIn(1, min(EDGE, pixels / width))
        return width to height
    }

    companion object {
        const val EDGE = 4096
        const val MAX_PIXELS = 3 * MIB
        fun budget(heap: Long) = (heap / 48).coerceIn(256L * KIB, MAX_PIXELS.toLong()).toInt()

        fun visible(x: Float, y: Float, w: Float, h: Float, viewWidth: Int, viewHeight: Int): PdfSlice? {
            if (w <= 0f || h <= 0f || viewWidth <= 0 || viewHeight <= 0) return null
            val l = (-x / w).coerceIn(0f, 1f)
            val t = (-y / h).coerceIn(0f, 1f)
            val r = ((viewWidth - x) / w).coerceIn(0f, 1f)
            val b = ((viewHeight - y) / h).coerceIn(0f, 1f)
            return if (l < r && t < b && (l > 0 || t > 0 || r < 1 || b < 1)) PdfSlice(l, t, r, b) else null
        }
    }
}
