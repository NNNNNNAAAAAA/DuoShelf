package cn.duoshelf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.FrameLayout
import android.widget.ImageView
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Recycled tiles never receive an old request's image. */
internal class PreviewIcon(ui: Ui, glyph: Glyph, color: Int) : FrameLayout(ui.ctx) {
    private val image = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = ui.shape(Color.TRANSPARENT, 13)
        clipToOutline = true
    }
    init {
        addView(ui.token(glyph, color), LayoutParams(MATCH, MATCH))
        addView(image, LayoutParams(MATCH, MATCH))
    }
    private var ticket: RemoteThumbnail? = null
    override fun onDetachedFromWindow() {
        ticket?.cancel()
        super.onDetachedFromWindow()
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) ticket?.cancel()
    }
    fun bind(item: Item, file: File?, video: Boolean, remote: ViewerFile? = null) {
        ticket?.cancel()
        ticket = null
        if (file != null) LocalPreview.bind(image, item, file, video)
        else if (remote != null) ticket = RemoteThumbnail(image, remote)
        else { image.tag = null; image.setImageDrawable(null) }
    }
}

internal object LocalPreview {
    private val images = object : LruCache<String,Bitmap>(12 * MIB) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val main = Handler(Looper.getMainLooper())
    private val pool = ThreadPoolExecutor(2,2,20,TimeUnit.SECONDS,LinkedBlockingDeque(48),
        ThreadPoolExecutor.DiscardOldestPolicy()).apply { allowCoreThreadTimeOut(true) }

    fun clear() { pool.queue.clear(); images.evictAll() }
    fun bind(image: ImageView, item: Item, file: File, video: Boolean) {
        val key = file.absolutePath + "\u0000" + item.modified + ":" + item.size
        val cached = images.get(key)
        image.tag = key
        image.setImageBitmap(cached)
        if (cached != null) return
        val target = WeakReference(image)
        val app = image.context.applicationContext
        pool.execute {
            try {
                val bitmap = images.get(key) ?: load(app, file, video) ?: return@execute
                if (bitmap.allocationByteCount < MIB) images.put(key, bitmap)
                main.post { target.get()?.takeIf { it.tag == key }?.setImageBitmap(bitmap) }
            } catch (_: Exception) {
                // A missing file, unavailable decoder or removable drive leaves the type icon.
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun load(app: Context, file: File, video: Boolean): Bitmap? {
        if (!app.canManage()) return null
        LocalFiles(app.volumes()).checked(file, false)
        if (Build.VERSION.SDK_INT >= 29) {
            val size = Size(176,176)
            return if (video) ThumbnailUtils.createVideoThumbnail(file,size,null)
                else ThumbnailUtils.createImageThumbnail(file,size,null)
        }
        if (video) return ThumbnailUtils.createVideoThumbnail(file.path,MediaStore.Images.Thumbnails.MICRO_KIND)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path,options)
        if (options.outWidth < 1 || options.outHeight < 1) return null
        val edge = maxOf(options.outWidth, options.outHeight)
        while (edge / options.inSampleSize.coerceAtLeast(1) > 320)
            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(file.path,options)
    }
}
