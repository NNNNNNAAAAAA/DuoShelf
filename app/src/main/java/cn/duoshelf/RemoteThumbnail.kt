package cn.duoshelf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** One bounded, low-priority reader for visible images. Never issue reads in system file callbacks. */
internal class RemoteThumbnail(image: ImageView, private val source: ViewerFile) {
    companion object {
        private const val FULL = 4 * MIB
        private val epoch = AtomicLong()
        private val main = Handler(Looper.getMainLooper())
        private val queue = ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS, LinkedBlockingDeque(36),
            ThreadPoolExecutor.DiscardOldestPolicy()).apply { allowCoreThreadTimeOut(true) }
        private val images = object : LruCache<Pair<Long, ViewerFile>, Bitmap>(6 * MIB) {
            override fun sizeOf(key: Pair<Long, ViewerFile>, value: Bitmap) = value.allocationByteCount
        }
        fun clear() {
            epoch.incrementAndGet()
            queue.queue.clear()
            images.evictAll()
        }
    }

    private val app = image.context.applicationContext
    private val target = WeakReference(image)
    private val generation = epoch.get()
    private val key = Connections.revision to source
    @Volatile private var stopped = false
    private fun valid() = !stopped && epoch.get() == generation && Connections.revision == key.first
    private fun visible() = target.get()?.let { it.tag === this && it.isShown && it.windowVisibility == android.view.View.VISIBLE } == true

    init {
        image.tag = this
        val cached = images.get(key)
        image.setImageBitmap(cached)
        if (cached == null && source.item.size > 0) main.postDelayed({
            if (valid() && visible()) queue.execute {
                if (!valid() || !allowed()) return@execute
                val result = images.get(key) ?: runCatching { load() }.getOrNull() ?: return@execute
                main.post {
                    if (valid() && visible()) {
                        images.put(key, result)
                        target.get()?.setImageBitmap(result)
                    }
                }
            }
        }, 160L)
    }

    fun cancel() { stopped = true }

    private fun allowed(): Boolean {
        return when (app.getSharedPreferences("manager", Context.MODE_PRIVATE).getString("remoteImages", "auto")) {
            "always" -> true
            "auto" -> runCatching { !app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered }
                .getOrDefault(false)
            else -> false
        }
    }

    private fun load(): Bitmap? {
        val embeddedOnly = source.item.size > FULL
        if (embeddedOnly && source.item.name.substringAfterLast('.').lowercase() !in listOf("jpg", "jpeg", "jpe", "jfif")) return null
        val bytes = source.prefix(app, if (embeddedOnly) 256 * KIB else FULL, ::valid)
        if (!valid()) return null
        val metadata = runCatching { ExifInterface(ByteArrayInputStream(bytes)) }.getOrNull()
        val data = if (embeddedOnly) metadata?.thumbnail ?: return null else bytes
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        if (opts.outWidth !in 1..65535 || opts.outHeight !in 1..65535 || !valid()) return null
        var sample = 1
        while (maxOf(opts.outWidth, opts.outHeight) / sample > 320) sample *= 2
        opts.inSampleSize = sample
        opts.inJustDecodeBounds = false
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, opts) ?: return null
        val orientation = metadata?.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) ?: 1
        val (degrees, mirror) = photoOrientation(orientation)
        if (degrees == 0 && !mirror) return bitmap
        val transform = Matrix().apply {
            if (mirror) setScale(-1f, 1f)
            postRotate(degrees.toFloat())
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
    }
}
