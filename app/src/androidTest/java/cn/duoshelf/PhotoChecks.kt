package cn.duoshelf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.media.ExifInterface
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.File

/** A drawn test chart with gradients, hard edges and diagonals. No user photos. */
private fun landscape(file: File, width: Int, height: Int) {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.scale(width / 1200f, height / 800f)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    fun gradient(a: String, b: String, start: Float, end: Float) {
        paint.shader = LinearGradient(0f, start, 0f, end, Color.parseColor(a), Color.parseColor(b), Shader.TileMode.CLAMP)
    }
    gradient("#32758E","#FFCE88",0f,460f)
    canvas.drawRect(0f,0f,1200f,500f,paint)
    paint.shader = null
    paint.color = Color.parseColor("#FFF0B4")
    canvas.drawCircle(794f,285f,93f,paint)
    fun ridge(color: String, vararg points: Int) {
        paint.shader = null
        paint.color = Color.parseColor(color)
        val path = Path().apply {
            moveTo(0f,800f)
            points.toList().chunked(2).forEach { lineTo(it[0].toFloat(), it[1].toFloat()) }
            lineTo(1200f,800f)
            close()
        }
        canvas.drawPath(path,paint)
    }
    ridge("#6A8F96",0,315,180,302,310,213,366,252,401,232,548,344,600,310,837,408,1020,296,1200,330)
    ridge("#316B77",0,309,155,241,358,352,460,370,628,435,774,415,890,380,1034,312,1200,265)
    gradient("#FFCE88","#2B8593",435f,715f)
    canvas.drawRect(0f,435f,1200f,800f,paint)
    paint.shader = null
    paint.color = Color.parseColor("#EBDFA1")
    repeat(18) {
        val x = 792 + it * 31 % 47
        val w = 88 - it * 4
        canvas.drawRect((x-w).toFloat(),440f+it*7,(x+w).toFloat(),443f+it*7,paint)
    }
    ridge("#164F54",0,261,123,338,267,382,302,451,501,509,730,672,1020,573,1200,481)
    ridge("#0E373E",0,443,144,548,273,550,527,669,708,727,939,582,1098,502,1200,477)
    repeat(40) {
        val x = it * 11f
        val y = 436f + x * 0.53f
        val h = 70f + it * 37 % 98
        paint.color = Color.parseColor("#0E373E")
        val tree = Path().apply {
            moveTo(x-16,y+40); lineTo(x,y-h); lineTo(x+16,y+40); close()
        }
        canvas.drawPath(tree,paint)
    }
    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
    bitmap.recycle()
}

internal fun LayoutChecks.exercisePhotos(profile: Profile, source: File) {
    val folder = File(source, "photos").apply { check(mkdir()) }
    val first = File(folder, "日落 · 湖畔.jpg")
    val other = File(folder, "竖版照片.jpg")
    landscape(first,1200,800)
    landscape(other,480,320)
    ExifInterface(other.path).apply {
        setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
        saveAttributes()
    }
    screen.book.login(profile.id).use { login ->
        SmbTree(login,"scratch").use { writer ->
            writer.write(first.name,first.length(),{}) { it.write(first.readBytes()) }
        }
    }
    val picture = ViewerFile(first.directoryEntry().item, remote = Remote(profile.server, "scratch", first.name),
        profile = profile.id)
    val items = listOf(ViewerFile(other.directoryEntry().item, other), picture)
    val exif = ExifInterface(other.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, -1)
    val direct = items.first().decodePhoto(runner.targetContext) { true }
    note("Image fixture EXIF=$exif decoded=" + direct.dimensions + " rotation=" + direct.degrees)
    direct.image.recycle()
    lateinit var activity: PhotoActivity
    fun surface() = activity.frame.all().filterIsInstance<PhotoSurface>().single()
    fun press(code: Int) {
        repeat(2) { action ->
            check(activity.dispatchKeyEvent(KeyEvent(action, code))) {
                "Unhandled viewer key $code action $action, focus=" + activity.frame.findFocus()?.contentDescription
            }
        }
    }
    ui { activity = create(PhotoActivity::class.java, PhotoActivity.intent(screen, items, 0)) }
    try {
        waitFor("local picture") { surface().photo != null }
        ui { check(surface().photo?.dimensions == "320 × 480") { "Wrong photo orientation " + surface().photo?.dimensions } }
        ui {
            val view = surface()
            if (screen.tv) {
                check(view.requestFocusFromTouch())
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                check(view.zoom == 2f)
                press(KeyEvent.KEYCODE_DPAD_LEFT)
                check(view.photo != null)
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                press(KeyEvent.KEYCODE_DPAD_RIGHT)
            } else {
                val time = SystemClock.uptimeMillis()
                for ((i, action) in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP).withIndex()) {
                    val event = MotionEvent.obtain(time,time+i*60,action,view.width * (0.85f - i*0.32f),view.height/2f,0)
                    view.dispatchTouchEvent(event)
                    event.recycle()
                }
            }
        }
        waitFor("SMB image without local copy") { surface().photo?.dimensions == "1200 × 800" }
        ui {
            fun button(label: String) = activity.frame.all().single { it.contentDescription == label }
            check(button(msg(R.string.zoom_in)).performClick() && surface().zoom > 1f)
            check(button(msg(R.string.fit_screen)).performClick() && surface().zoom == 1f)
            check(button(msg(R.string.add_favorite)).performClick())
            check(picture.favorite() in FavoriteStore(screen).snapshot())
            check(button(msg(R.string.open_with)).isClickable)
        }
        frame("photo",activity)
        if (screen.tv) {
            ui {
                check(surface().requestFocusFromTouch())
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                press(KeyEvent.KEYCODE_DPAD_CENTER)
            }
            fun toolsVisible() = activity.frame.all().single { it.contentDescription == msg(R.string.open_with) }.isShown
            waitFor("TV tools clear the image") { !toolsVisible() }
            ui { press(KeyEvent.KEYCODE_DPAD_UP) }
            waitFor("TV viewer controls restore") { toolsVisible() && activity.frame.findFocus()?.contentDescription == msg(R.string.open_with) }
            ui {
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                check(surface().hasFocus())
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                check(activity.frame.findFocus()?.contentDescription == msg(R.string.fit_screen))
                press(KeyEvent.KEYCODE_DPAD_UP)
                check(surface().hasFocus())
            }
            note("TV photo tools hid and restored, both control rows and key releases passed")
        }
        ui {
            check(activity.frame.all().single { it.contentDescription == msg(R.string.remove_favorite) }.performClick())
            check(picture.favorite() !in FavoriteStore(screen).snapshot())
        }
        note("Local EXIF orientation, next SMB picture, zoom, reset and image favorites passed")
    } finally {
        ui { release(activity); viewHost.setContentView(screen.frame) }
    }
}
