package cn.duoshelf

import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.graphics.pdf.PdfDocument
import android.os.Bundle
import android.os.Process
import android.os.ResultReceiver
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

private fun wave(): ByteArray {
    val size = 8000 * 2 * 3
    return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(size + 36); put("WAVEfmt ".toByteArray())
        putInt(16); putShort(1); putShort(1)
        putInt(8000); putInt(16000); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(size)
        repeat(size / 2) { putShort(((it % 32 - 16) * 40).toShort()) }
    }.array()
}

internal fun checkViewerTasks(screen: Screen, television: Boolean, root: File) {
    val readOnly = Intent.FLAG_GRANT_READ_URI_PERMISSION
    for (name in listOf("video.MP4", "audio.mp3", "book.pdf")) {
        val file = ViewerFile(Item(name, false, 1, 0), File(root, name))
        val view = file.intent(screen)
        val expected = if (television && name == "video.MP4") readOnly or Intent.FLAG_ACTIVITY_NEW_TASK else readOnly
        check(view.action == Intent.ACTION_VIEW && view.flags == expected)
        check(view.component == null && view.`package` == null)
        check(view.data?.scheme == "content" && view.clipData?.getItemAt(0)?.uri == view.data)
        val send = file.intent(screen, share = true)
        check(send.action == Intent.ACTION_SEND && send.flags == readOnly)
    }
}

internal fun exerciseExternalApps(runner: Instrumentation, screen: MainActivity, profile: Profile,
                                  root: File, note: (String) -> Unit) {
    val document = ByteArrayOutputStream()
    val pdf = PdfDocument()
    try {
        val page = pdf.startPage(PdfDocument.PageInfo.Builder(210,297,1).create())
        page.canvas.drawColor(android.graphics.Color.CYAN)
        pdf.finishPage(page)
        pdf.writeTo(document)
    } finally { pdf.close() }
    fun sample(name: String) = runner.context.assets.open(name).use { it.readBytes() }
    val fixtures = mapOf("音乐样本.WAV" to wave(),
        "音乐样本.Mp3" to sample("seek-tone.mp3"),
        "无损音乐.flac" to sample("seek-tone.flac"),
        "演示片段.mp4" to sample("seek-sample.mp4"),
        "说明书.pdf" to document.toByteArray())
    screen.book.login(profile.id).use { login ->
        SmbTree(login,"scratch").use { tree ->
            for ((name, data) in fixtures) tree.write(name, data.size.toLong(), {}) { it.write(data) }
        }
    }
    val sibling = File(root,"other.txt").apply { writeText("not granted") }
    val otherUri = ViewerFile(sibling.entry().item, sibling).intent(screen).data.toString()
    for ((name, data) in fixtures) {
        val local = File(root,name).apply { writeBytes(data) }
        val item = local.directoryEntry().item
        for (target in listOf(ViewerFile(item,local), ViewerFile(item, remote =
            Remote(profile.server, "scratch", name), profile = profile.id))) {
            val result = ArrayBlockingQueue<Bundle>(1)
            val reply = object : ResultReceiver(null) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) { result.offer(checkNotNull(resultData)) }
            }
            val request = target.intent(screen)
            check(request.action == Intent.ACTION_VIEW && request.flags == Intent.FLAG_GRANT_READ_URI_PERMISSION)
            check(request.data?.scheme == "content" && request.data?.authority == "cn.duoshelf.qa.open")
            check(request.clipData?.getItemAt(0)?.uri == request.data)
            check(request.type == mediaType(name))
            val chooser = Intent.createChooser(request, msg(R.string.open_with))
            check(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            request.component = ComponentName(runner.context.packageName,"cn.duoshelf.ViewerProbe")
            request.putExtra("reply",reply)
            request.putExtra("other",otherUri)
            runner.runOnMainSync { screen.startActivity(request) }
            val response = result.poll(25, TimeUnit.SECONDS) ?: error("No test viewer result for $name")
            check(!response.containsKey("failure")) { "External reader $name remote=" + (target.remote != null) +
                " " + response.getString("failure") }
            check(response.getInt("uid") != Process.myUid())
            val deadline = SystemClock.uptimeMillis() + 12000
            while (true) {
                var ready = false
                runner.runOnMainSync { ready = screen.active && screen.hasWindowFocus() }
                if (ready) break
                if (SystemClock.uptimeMillis() >= deadline) {
                    var detail = ""
                    runner.runOnMainSync {
                        detail = "active=" + screen.active + " focus=" + screen.hasWindowFocus() +
                            " attached=" + screen.window.decorView.isAttachedToWindow +
                            " windows=" + android.view.inspector.WindowInspector.getGlobalWindowViews()
                                .map { it.javaClass.simpleName + "/" + it.hasWindowFocus() }
                    }
                    error("Did not return from external viewer $name $detail")
                }
                SystemClock.sleep(80)
            }
        }
        val action = if (mediaType(name) == "application/pdf") "rendered and verified pixels" else "read after seek"
        note("Independent UID: local + SMB " + mediaType(name) + " " + action + ", no write or sibling grant")
    }
}
