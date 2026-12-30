package cn.duoshelf

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.Closeable
import java.util.UUID

internal data class PdfRequest(val page: Int, val width: Int, val height: Int, val detail: PdfSlice? = null)
internal class PdfPassword : Exception()

/** Keep the latest page/viewport when a user holds a key or pinches while a render is running. */
internal class PdfChannel(
    private val app: Context,
    private val file: PreparedDocument,
    private val valid: () -> Boolean,
    private val password: () -> CharArray?,
    private val display: (PdfRequest, Int, Bitmap) -> Unit,
    private val fail: (PdfRequest, Throwable) -> Unit
) : ServiceConnection, Closeable {
    private val handler = Handler(Looper.getMainLooper())
    private var service: Messenger? = null
    private var bound = false
    private var next: PdfRequest? = null
    private var current: PdfRequest? = null
    private var serial = 0
    @Volatile private var closed = false
    private val timeout = Runnable { unavailable() }
    private val replies = Messenger(Handler(Looper.getMainLooper()) { reply ->
        if (!closed && reply.what == serial && current != null) {
            val result = runCatching {
                when (reply.arg2) {
                    PdfRenderService.LOCKED -> throw PdfPassword()
                    PdfRenderService.MEMORY -> throw LocalFailure(msg(R.string.page_memory))
                    PdfRenderService.OK -> {
                        require(reply.arg1 > 0 && reply.sendingUid != Process.myUid() &&
                            reply.data.getInt("uid") == reply.sendingUid) { msg(R.string.pdf_isolation) }
                        val bitmap = requireNotNull(reply.data.parcel<Bitmap>("page"))
                        require(bitmap.width in 1..PdfSlice.EDGE && bitmap.height in 1..PdfSlice.EDGE &&
                            bitmap.width.toLong() * bitmap.height <= PdfSlice.MAX_PIXELS)
                        bitmap
                    }
                    else -> throw LocalFailure(msg(R.string.pdf_invalid))
                }
            }
            complete(reply.arg1, result)
        }
        true
    })

    fun render(request: PdfRequest) {
        if (closed) return
        next = request
        if (!bound) {
            val action = Intent(app, PdfRenderService::class.java)
            bound = try {
                if (Build.VERSION.SDK_INT >= 29) app.bindIsolatedService(action, Context.BIND_AUTO_CREATE,
                    UUID.randomUUID().toString().replace("-", ""), app.mainExecutor, this)
                else app.bindService(action, this, Context.BIND_AUTO_CREATE)
            } catch (_: Exception) { false }
            if (!bound) { unavailable(); return }
            handler.postDelayed(timeout, 25_000)
        }
        send()
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (closed) return
        service = Messenger(binder)
        send()
    }
    override fun onBindingDied(name: ComponentName) = disconnected()
    override fun onNullBinding(name: ComponentName) = disconnected()
    override fun onServiceDisconnected(name: ComponentName) = disconnected()

    private fun disconnected() {
        service = null
        if (current != null || next != null) unavailable()
        else if (bound) {
            bound = false
            app.unbindService(this)
        }
    }

    private fun unavailable() {
        val request = next ?: current
        close()
        if (request != null) fail(request, LocalFailure(msg(R.string.pdf_timeout)))
    }

    private fun send() {
        val peer = service ?: return
        val request = next ?: return
        if (current != null || closed) return
        val id = ++serial
        current = request
        next = null
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 30_000)
        val secret = password()?.copyOf()
        Screen.background.execute {
            try {
                if (closed || !valid()) throw Stopped()
                file.check()
                ParcelFileDescriptor.open(file.path, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    val slice = request.detail ?: PdfSlice()
                    val data = Bundle().apply {
                        putParcelable("file", fd)
                        if (secret != null) putString("password", String(secret))
                        putInt("width", request.width)
                        putInt("height", request.height)
                        putInt("pixels", PdfSlice.budget(Runtime.getRuntime().maxMemory()))
                        putFloat("left", slice.left)
                        putFloat("top", slice.top)
                        putFloat("right", slice.right)
                        putFloat("bottom", slice.bottom)
                    }
                    if (closed || !valid()) throw Stopped()
                    peer.send(Message.obtain().apply {
                        what = id
                        arg1 = request.page
                        replyTo = replies
                        this.data = data
                    })
                }
            } catch (error: Exception) {
                handler.post {
                    if (!closed && serial == id && current != null) {
                        val why = if (error is LocalFailure || error is Stopped) error
                            else LocalFailure(msg(R.string.pdf_read_failed), error)
                        complete(0, Result.failure(why))
                    }
                }
            } finally { secret?.fill('\u0000') }
        }
    }

    private fun complete(count: Int, result: Result<Bitmap>) {
        val request = current ?: return
        handler.removeCallbacks(timeout)
        current = null
        if (next != null) {
            result.getOrNull()?.recycle()
            send()
        } else if (valid()) {
            result.onSuccess { display(request, count, it) }.onFailure { fail(request, it) }
        } else {
            result.getOrNull()?.recycle()
            fail(request, Stopped())
        }
    }

    override fun close() {
        closed = true
        next = null
        current = null
        service = null
        handler.removeCallbacks(timeout)
        if (bound) {
            bound = false
            app.unbindService(this)
        }
    }
}
