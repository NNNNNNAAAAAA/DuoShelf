package cn.duoshelf

import android.annotation.TargetApi
import android.app.Instrumentation
import android.app.LocaleConfig
import android.app.LocaleManager
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** Exercise the real picker, including activity recreation, in the private QA app on an emulator. */
@TargetApi(29)
internal class LanguageChecks(private val runner: Instrumentation, private val note: (String) -> Unit) {
    private val context = runner.targetContext
    private val app = context.applicationContext as PrivateApp
    private val monitor = runner.addMonitor(MainActivity::class.java.name, null, false)
    private val screen get() = monitor.lastActivity as? MainActivity

    private fun ui(action: () -> Unit) {
        var problem: Throwable? = null
        runner.runOnMainSync { runCatching { action() }.onFailure { problem = it } }
        problem?.let { throw it }
    }

    private fun await(what: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 18000
        while (true) {
            var ok = false
            ui { ok = ready() }
            if (ok) return
            check(SystemClock.uptimeMillis() < deadline) { "Timeout: $what, language " + Languages.selected(context) }
            SystemClock.sleep(80)
        }
    }

    private fun View.all(): Sequence<View> = sequence {
        yield(this@all)
        if (this@all is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).all())
    }

    private fun focusedViews() = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.hasWindowFocus() }.flatMap { it.all() }

    private fun click(view: View) {
        var button = view
        while (!button.isClickable) button = button.parent as View
        check(button.performClick())
    }

    private fun switch(language: AppLanguage, tv: Boolean, expected: String) {
        val before = Languages.selected(context)
        await("home") {
            val main = screen ?: return@await false
            if (!main.active || !main.hasWindowFocus()) return@await false
            val gear = main.frame.all().firstOrNull { it.contentDescription == msg(R.string.settings) } ?: return@await false
            click(gear)
            true
        }
        await("language row") {
            val row = focusedViews().filterIsInstance<TextView>().firstOrNull {
                it.text == "Language" || it.text.endsWith(" · Language")
            } ?: return@await false
            check(focusedViews().filterIsInstance<TextView>().any { it.text == before.label() })
            click(row)
            true
        }
        lateinit var list: ListView
        await("picker") {
            val picker = focusedViews().filterIsInstance<ListView>().firstOrNull { it.count == 7 } ?: return@await false
            list = picker
            check(list.checkedItemPosition == before.ordinal)
            check(AppLanguage.entries.map { it.label() } == (0 until 7).map { list.adapter.getItem(it).toString() })
            !tv || list.isFocused && list.selectedItemPosition == before.ordinal
        }
        if (tv) {
            val delta = language.ordinal - before.ordinal
            repeat(kotlin.math.abs(delta)) {
                runner.sendKeyDownUpSync(if (delta > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)
            }
            await("remote selection") { list.isFocused && list.selectedItemPosition == language.ordinal }
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        } else {
            ui { list.setSelection(language.ordinal) }
            await("visible language") {
                val row = list.getChildAt(language.ordinal - list.firstVisiblePosition) ?: return@await false
                list.performItemClick(row, language.ordinal, list.adapter.getItemId(language.ordinal))
            }
        }
        await("selected $language") {
            val main = screen ?: return@await false
            main.active && main.hasWindowFocus() && main.frame.width > 0 &&
                Languages.selected(main) == language && msg(R.string.settings) == expected &&
                main.frame.all().any { it.contentDescription == expected }
        }
        ui {
            val main = requireNotNull(screen)
            if (Build.VERSION.SDK_INT >= 33) {
                // Model the stale application resources observed on the first background SEND.
                val previous = if (main.resources.configuration.locales[0].language == "de") Locale.ENGLISH else Locale.GERMAN
                AppText.bind(app.createConfigurationContext(Configuration().apply { setLocale(previous) }))
                check(msg(R.string.incoming_title) != main.getString(R.string.incoming_title))
                Languages.register(main)
                check(AppText.locale == main.resources.configuration.locales[0])
                check(msg(R.string.incoming_title) == main.getString(R.string.incoming_title))
            }
            for (id in listOf(R.string.settings, R.string.language, R.string.copy, R.string.transfer_progress,
                    R.string.chapter_list, R.string.remote_delete_question, R.string.auto_check)) {
                check(main.getString(id) == msg(id))
            }
            check(main.workspace.tabs.first().at == Place.Device(app.privateVolume!!))
            check(main.workspace.tabs.first().query == "100% Мова 中文")
            check(main.workspace.tabs.size == 2 && main.workspace.current.at == Place.Home)
            check(Phase.COPYING.title == main.getString(R.string.copying))
            check(Category.DOCS.title == main.getString(R.string.documents))
            check(Protocol.SFTP.caption == main.getString(R.string.sftp_caption))
            val old = JSONObject().put("operation", "移动").put("protocol", "本机 → SMB / CIFS")
                .put("name", "本机 → 移动").put("plan", "本机移动")
            check(old.isMove() && old.operationLabel() == msg(R.string.move))
            check(old.planLabel() == msg(R.string.local_move) && old.routeLabel().startsWith(msg(R.string.local)))
            check(old.historyName() == "本机 → 移动")
        }
        ui { checkCommands(requireNotNull(screen)) }
        note("Picker $language → $expected · tabs, history, transfer, protocol and narrow buttons OK")
    }

    private fun checkCommands(main: MainActivity) {
        for (dp in listOf(272, 328, 620)) {
            val buttons = listOf(R.string.copy, R.string.cut, R.string.compress, R.string.trash_action)
                .map { main.ui.button(msg(it), false) {} }
            val group = SelectionButtons(main, buttons)
            group.measure(View.MeasureSpec.makeMeasureSpec(main.dp(dp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            group.layout(0, 0, group.measuredWidth, group.measuredHeight)
            for (button in buttons) {
                check(button.left >= 0 && button.right <= group.width && button.bottom <= group.height)
                check(button.width >= main.dp(48) && button.height >= main.dp(48))
                check(button.layout.height <= button.height - button.compoundPaddingTop - button.compoundPaddingBottom)
                check(button.layout.getLineEnd(button.lineCount - 1) == button.text.length)
            }
            buttons.zipWithNext().forEach { (a, b) -> check(a.right < b.left || a.bottom < b.top) }
        }
    }

    private fun systemTags(): String = if (Build.VERSION.SDK_INT >= 33) {
        context.getSystemService(LocaleManager::class.java).systemLocales.toLanguageTags()
    } else Resources.getSystem().configuration.locales.toLanguageTags()

    fun run() {
        check(Build.VERSION.SDK_INT >= 29 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        if (Build.VERSION.SDK_INT >= 33) {
            val config = LocaleConfig(context)
            check(config.status == LocaleConfig.STATUS_SUCCESS)
            val tags = requireNotNull(config.supportedLocales).toLanguageTags().split(',').toSet()
            check(tags == AppLanguage.entries.drop(1).map { it.tag }.toSet()) { "Unexpected app languages $tags" }
            note("Android app language configuration matches all six choices")
        }
        val system = systemTags()
        val original = Languages.selected(context)
        val tv = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION
        val directory = File(app.cacheDir, "localization-test")
        check(directory.mkdir() || directory.isDirectory)
        app.privateVolume = directory
        app.television = tv
        val expected = mapOf("zh" to "设置", "en" to "Settings", "de" to "Einstellungen", "es" to "Ajustes",
            "ru" to "Настройки", "uk" to "Налаштування")
        val systemLabel = system.split(',').firstNotNullOfOrNull {
            expected[Locale.forLanguageTag(it).language]
        } ?: "Settings"
        try {
            val main = runner.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui {
                main.workspace.current.enter(Place.Device(directory))
                main.workspace.current.query = "100% Мова 中文"
                main.workspace.newTab()
                main.render()
            }
            for (lang in AppLanguage.entries.drop(1) + AppLanguage.SYSTEM) {
                switch(lang, tv, expected[lang.tag] ?: systemLabel)
                check(system == systemTags()) { "Device language changed from $system to " + systemTags() }
            }
            note("Android " + Build.VERSION.SDK_INT + (if (tv) " D-pad" else " touch") + " · system locales unchanged")
        } finally {
            ui { screen?.let { if (!it.isDestroyed) Languages.choose(it, original) } }
            runner.waitForIdleSync()
            ui { screen?.finish() }
            runner.removeMonitor(monitor)
            app.privateVolume = null
            app.television = false
            directory.delete()
        }
    }
}
