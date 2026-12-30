package cn.duoshelf

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.Process

@Suppress("DEPRECATION")
internal inline fun <reified T : Parcelable> Bundle.parcel(name: String): T? =
    if (Build.VERSION.SDK_INT >= 33) getParcelable(name, T::class.java) else getParcelable(name)

/**
 * The isolated service receives a read-only descriptor, never a path, connection or URI grant.
 * It keeps no open document between jobs. At most one page per client is in flight.
 */
class PdfRenderService : Service() {
    internal companion object {
        const val OK = 1
        const val LOCKED = 2
        const val FAILED = 3
        const val MEMORY = 4
    }

    private val worker = HandlerThread("PdfRender")
    private lateinit var endpoint: Messenger

    override fun onCreate() {
        super.onCreate()
        worker.start()
        endpoint = Messenger(Handler(worker.looper) { request ->
            val response = Message.obtain().apply { what = request.what; arg2 = FAILED }
            try {
                val data = request.data
                val fd = requireNotNull(data.parcel<ParcelFileDescriptor>("file"))
                // PdfRenderer takes ownership on success. A rejected document is closed here.
                val pdf = try {
                    val password = data.getString("password")
                    if (Build.VERSION.SDK_INT >= 35 && password != null) {
                        PdfRenderer(fd, LoadParams.Builder().setPassword(password).build())
                    } else PdfRenderer(fd)
                } catch (error: Throwable) {
                    fd.close()
                    throw error
                }
                pdf.use { document ->
                    require(request.arg1 in 0 until document.pageCount)
                    response.arg1 = document.pageCount
                    document.openPage(request.arg1).use { page ->
                        val slice = PdfSlice(data.getFloat("left"), data.getFloat("top"),
                            data.getFloat("right"), data.getFloat("bottom"))
                        val (w, h) = slice.dimensions(page.width, page.height, data.getInt("width"),
                            data.getInt("height"), minOf(data.getInt("pixels"), PdfSlice.budget(Runtime.getRuntime().maxMemory())))
                        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        image.eraseColor(Color.WHITE)
                        val matrix = Matrix()
                        require(matrix.setRectToRect(
                            RectF(slice.left * page.width, slice.top * page.height,
                                slice.right * page.width, slice.bottom * page.height),
                            RectF(0f, 0f, w.toFloat(), h.toFloat()), Matrix.ScaleToFit.FILL))
                        page.render(image, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        // The bitmap is transported as shared pixels, not an inline byte array.
                        val result = if (Build.VERSION.SDK_INT >= 31) image.asShared() else image
                        if (result !== image) image.recycle()
                        response.data = Bundle().apply {
                            putParcelable("page", result)
                            putInt("uid", Process.myUid())
                        }
                    }
                }
                response.arg2 = OK
            } catch (_: SecurityException) {
                response.arg2 = LOCKED
            } catch (_: OutOfMemoryError) {
                response.arg2 = MEMORY
            } catch (_: Exception) {
                response.arg2 = FAILED
            }
            try { request.replyTo?.send(response) } catch (_: Exception) { /* viewer already closed */ }
            true
        })
    }

    override fun onBind(intent: Intent) = endpoint.binder

    override fun onDestroy() {
        worker.quitSafely()
        super.onDestroy()
    }
}
