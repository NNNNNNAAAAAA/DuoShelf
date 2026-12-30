package cn.duoshelf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.media.ExifInterface
import android.os.CancellationSignal
import android.system.Os
import android.system.OsConstants
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.SequenceInputStream
import kotlin.math.abs
import kotlin.math.min

internal data class Photo(val image: Bitmap, val width: Int, val height: Int, val degrees: Int, val mirror: Boolean) {
    val upright get() = degrees % 180 == 0
    val dimensions get() = if (upright) "$width × $height" else "$height × $width"
}

internal fun previewSample(width: Int, height: Int, heap: Long): Int {
    require(width > 0 && height > 0)
    // Keep room for the previous frame, decoder scratch buffers, file list and transfers.
    val pixels = minOf(6L * MIB, heap / 32).coerceAtLeast(1)
    var sample = 1
    while (true) {
        val w = (width + sample.toLong() - 1) / sample
        val h = (height + sample.toLong() - 1) / sample
        if (w * h <= pixels && maxOf(w, h) <= 8192) return sample
        require(sample < (1 shl 30))
        sample *= 2
    }
}

internal fun photoOrientation(orientation: Int): Pair<Int, Boolean> {
    val degrees = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSVERSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSPOSE -> 270
        else -> 0
    }
    val mirror = orientation in intArrayOf(ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
        ExifInterface.ORIENTATION_FLIP_VERTICAL, ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE)
    return degrees to mirror
}

internal fun ViewerFile.decodePhoto(ctx: Context, valid: () -> Boolean) = decodePhoto(ctx, null, valid)

internal fun ViewerFile.decodePhoto(ctx: Context, signal: CancellationSignal?, valid: () -> Boolean): Photo {
    if (incoming == null) return decodeSeekablePhoto(ctx, valid)
    return readIncoming(ctx, signal, valid) { stream ->
        // A pipe may only be opened once. Replay the bounded header for decoding, never the entire image.
        val header = stream.previewPrefix(MIB, valid)
        capture?.remember(header, MIB, ctx.cacheDir)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(header, 0, header.size, options)
        val width = options.outWidth
        val height = options.outHeight
        options.inSampleSize = previewSample(width, height, Runtime.getRuntime().maxMemory())
        if (!valid()) throw Stopped()
        val orientation = try {
            ExifInterface(ByteArrayInputStream(header)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }
        val (degrees, mirror) = photoOrientation(orientation)
        if (!valid()) throw Stopped()
        options.inJustDecodeBounds = false
        val replay = SequenceInputStream(ByteArrayInputStream(header), stream)
        val image = BitmapFactory.decodeStream(replay, null, options)
            ?: throw IOException(msg(R.string.image_decode_failed))
        Photo(image, width, height, degrees, mirror)
    }
}

private fun ViewerFile.decodeSeekablePhoto(ctx: Context, valid: () -> Boolean): Photo = open(ctx, valid).use { descriptor ->
    val fd = descriptor.fileDescriptor
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFileDescriptor(fd, null, options)
    val width = options.outWidth
    val height = options.outHeight
    options.inSampleSize = previewSample(width, height, Runtime.getRuntime().maxMemory())
    if (!valid()) throw IOException(msg(R.string.preview_cancelled))
    val orientation = try {
        Os.lseek(fd, 0L, OsConstants.SEEK_SET)
        ExifInterface(fd).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }
    val (degrees, mirror) = photoOrientation(orientation)
    if (!valid()) throw IOException(msg(R.string.preview_cancelled))
    Os.lseek(fd, 0L, OsConstants.SEEK_SET)
    options.inJustDecodeBounds = false
    val image = BitmapFactory.decodeFileDescriptor(fd, null, options) ?: throw IOException(msg(R.string.image_decode_failed))
    Photo(image, width, height, degrees, mirror)
}

internal class PhotoSurface(ctx: Context, private val step: (Int) -> Unit, private val onZoom: (Float) -> Unit) : View(ctx) {
    constructor(ctx: Context) : this(ctx, {}, {})

    // PDF pages may ask for a crisp, re-rendered viewport after a zoom.
    var overlay: ((Canvas, Float, Float, Float, Float) -> Unit)? = null
    var photo: Photo? = null
        set(value) {
            field = value
            zoom = 1f
            dx = 0f
            dy = 0f
            onZoom(zoom)
            invalidate()
        }
    var zoom = 1f
        private set
    private var dx = 0f
    private var dy = 0f
    private var startX = 0f
    private var startY = 0f
    private var swipe = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomAt(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent) = performClick()
        override fun onDoubleTap(e: MotionEvent): Boolean {
            swipe = false
            zoomAt(if (zoom > 1f) 1f else 2.5f, e.x, e.y)
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (zoom > 1f && !pinch.isInProgress) pan(-distanceX, -distanceY)
            return true
        }
    })

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // Single taps call performClick from the GestureDetector once a double tap is ruled out.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                swipe = zoom == 1f
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> swipe = false
        }
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP && swipe && zoom == 1f) {
            val move = event.x - startX
            if (abs(move) >= context.dp(54) && abs(move) > abs(event.y - startY) * 1.4f)
                step(if (move < 0) 1 else -1)
        }
        return true
    }

    fun zoomAt(scale: Float, x: Float = width / 2f, y: Float = height / 2f) {
        if (photo == null || !scale.isFinite()) return
        val newScale = scale.coerceIn(1f, 8f)
        val factor = newScale / zoom
        dx += (x - width / 2f - dx) * (1f - factor)
        dy += (y - height / 2f - dy) * (1f - factor)
        zoom = newScale
        onZoom(zoom)
        invalidate()
    }

    fun pan(x: Float, y: Float) {
        dx += x
        dy += y
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val frame = photo ?: return
        val image = frame.image
        val w = if (frame.upright) image.width else image.height
        val h = if (frame.upright) image.height else image.width
        val scale = min(width.toFloat() / w, height.toFloat() / h) * zoom
        val maxX = ((w * scale - width) / 2).coerceAtLeast(0f)
        val maxY = ((h * scale - height) / 2).coerceAtLeast(0f)
        dx = dx.coerceIn(-maxX, maxX)
        dy = dy.coerceIn(-maxY, maxY)
        canvas.save()
        canvas.translate(width / 2f + dx, height / 2f + dy)
        canvas.scale(scale, scale)
        canvas.rotate(frame.degrees.toFloat())
        if (frame.mirror) canvas.scale(-1f, 1f)
        canvas.drawBitmap(image, -image.width / 2f, -image.height / 2f, paint)
        canvas.restore()
        overlay?.invoke(canvas, width / 2f + dx - w * scale / 2f,
            height / 2f + dy - h * scale / 2f, w * scale, h * scale)
    }
}
