package cn.duoshelf

import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.util.UUID

/** Exercise an actual app window, an active directory watch and an open media descriptor together. */
internal fun PlaybackChecks.window(runner: Instrumentation, login: Login, note: (String) -> Unit) {
    val app = runner.targetContext
    check(app.packageName == "cn.duoshelf.qa" && login.server.host == "10.0.2.2")
    check(Build.VERSION.SDK_INT >= 37 && Build.HARDWARE in setOf("ranchu", "goldfish"))
    val shell = runner.uiAutomation
    fun command(text: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        shell.executeShellCommand(text)).bufferedReader().use { it.readText().trim() }
    check(command("getprop ro.kernel.qemu") == "1")
    check("mode=fullscreen" in command("wm get-display-windowing-mode"))
    val screen = runner.startActivitySync(Intent(app, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    val profile = Profile(UUID.randomUUID().toString(), "AVD window", login.server, login.user)
    val book = Connections(app)
    val folder = Place.Share(profile.id, "sample", "")
    fun ui(block: () -> Unit) {
        var problem: Throwable? = null
        runner.runOnMainSync { runCatching { block() }.onFailure { problem = it } }
        problem?.let { throw it }
    }
    fun await(reason: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (true) {
            var ready = false
            ui {
                check(!screen.isDestroyed && !screen.isFinishing) { "Unexpected activity recreation" }
                ready = condition()
            }
            if (ready) return
            check(SystemClock.elapsedRealtime() < deadline) { reason }
            SystemClock.sleep(120)
        }
    }

    try {
        book.remember(profile, login)
        lateinit var tab: Tab
        ui {
            tab = screen.workspace.current
            screen.go(tab, folder)
        }
        await("SMB directory") { !tab.loading && tab.rows.any { it.item.name == "DuoShelf-speed.bin" } }
        var generation = 0
        ui {
            tab.choosing = true
            tab.selected += tab.rows.single { it.item.name == "DuoShelf-speed.bin" }
            screen.render()
            generation = tab.generation
        }
        val name = "DuoShelf-ranges.mkv"
        val intent = ViewerFile(Item(name, false, (1L shl 32) + 11003, 0),
            remote = Remote(login.server, "sample", name), profile = profile.id).intent(app)
        checkNotNull(app.contentResolver.openFileDescriptor(checkNotNull(intent.data), "r")).use { media ->
            repeat(6) { cycle ->
                for (mode in listOf(5, 1)) {
                    command("wm set-display-windowing-mode $mode")
                    await("window mode $mode") {
                        screen.isInMultiWindowMode == (mode == 5) && screen.active && screen.frame.width > 0
                    }
                    if (mode == 5) command("am task resize " + screen.taskId + " 36 260 734 1450")
                    SystemClock.sleep(450)
                    verify(media, cycle * 4L * MIB + mode * 128L * KIB, 8192)
                    ui {
                        check(screen.workspace.current === tab && tab.at == folder)
                        check(tab.choosing && tab.selected.single().item.name == "DuoShelf-speed.bin")
                        check(tab.generation == generation && !tab.loading && tab.error.isEmpty())
                        check(tab in screen.directories.views)
                    }
                }
            }
        }
        note("6 real freeform/fullscreen cycles preserved the Activity, SMB folder, selection and media reads")
    } finally {
        try {
            command("wm set-display-windowing-mode 1")
        } finally {
            ui { screen.finish() }
            book.disconnect(profile.id, true)
        }
    }
}
