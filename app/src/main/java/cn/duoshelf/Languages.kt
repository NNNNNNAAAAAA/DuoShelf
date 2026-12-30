package cn.duoshelf

import android.app.AlertDialog
import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.os.Process
import java.util.Locale
import java.util.WeakHashMap

/** Non-UI models and transfer workers also need the language of this app, never an Activity. */
internal object AppText {
    @Volatile var locale: Locale = Locale.ENGLISH
    @Volatile lateinit var resolve: (Int, Array<out Any>) -> String

    fun bind(context: Context) {
        val resources = context.resources
        locale = resources.configuration.locales[0] ?: Locale.ENGLISH
        resolve = { id, args ->
            if (args.isEmpty()) resources.getString(id) else resources.getString(id, *args)
        }
    }
}

internal fun msg(id: Int, vararg args: Any) = AppText.resolve(id, args)

open class DuoShelfApp : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // The isolated PDF process has no access to the user's preferences.
        AppText.bind(if (Process.isApplicationUid(Process.myUid())) Languages.localized(base) else base)
    }

    override fun onCreate() {
        super.onCreate()
        if (Process.isApplicationUid(Process.myUid())) {
            Languages.migrate(this)
            val started = System.currentTimeMillis()
            Screen.background.execute {
                // Only transient files created before this process. Do not touch active or unrelated cache entries.
                val temporary = Regex("(?:incoming|document)-[0-9]+[.]tmp")
                runCatching { cacheDir.listFiles()?.forEach { file ->
                    if (temporary.matches(file.name) && file.isFile && file.lastModified() in 1L until started) file.delete()
                } }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (Process.isApplicationUid(Process.myUid())) AppText.bind(Languages.localized(this))
    }
}

internal enum class AppLanguage(val tag: String, val nativeName: String) {
    SYSTEM("", ""),
    CHINESE("zh", "简体中文"),
    ENGLISH("en", "English"),
    GERMAN("de", "Deutsch"),
    SPANISH("es", "Español"),
    RUSSIAN("ru", "Русский"),
    UKRAINIAN("uk", "Українська");

    fun label() = if (this == SYSTEM) msg(R.string.follow_system) else nativeName

    companion object {
        fun from(tag: String?) = entries.firstOrNull { it.tag == tag } ?: SYSTEM
    }
}

internal object Languages {
    private const val KEY = "language"
    private fun prefs(context: Context) = context.getSharedPreferences("manager", Context.MODE_PRIVATE)

    // Only the old Android implementation needs to refresh other open windows itself.
    private val windows = WeakHashMap<Screen, Unit>()
    fun register(screen: Screen) {
        if (Build.VERSION.SDK_INT < 33) {
            windows[screen] = Unit
            return
        }
        // While this process was cached Android may have changed the per-app locale.
        // A new Activity (notably a share target) can have its updated configuration
        // before Application.onConfigurationChanged. Bind before creating any labels.
        val visible = screen.resources.configuration.locales
        if (!visible.isEmpty && AppText.locale != visible[0]) {
            val app = screen.applicationContext
            val localized = if (app.resources.configuration.locales == visible) app
                else app.createConfigurationContext(Configuration().apply { setLocales(visible) })
            AppText.bind(localized)
        }
    }

    fun unregister(screen: Screen) { windows.remove(screen) }

    fun selected(context: Context): AppLanguage {
        val tag = if (Build.VERSION.SDK_INT >= 33) {
            val locales = context.getSystemService(LocaleManager::class.java).applicationLocales
            if (locales.isEmpty) null else locales[0]?.language
        } else prefs(context).getString(KEY, null)
        return AppLanguage.from(tag)
    }

    fun localized(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        val choice = selected(base)
        if (choice == AppLanguage.SYSTEM) return base
        // Override only the locale, so night mode, font scale and window resizing still follow Android.
        return base.createConfigurationContext(Configuration().apply {
            setLocales(LocaleList.forLanguageTags(choice.tag))
        })
    }

    fun migrate(app: Application) {
        if (Build.VERSION.SDK_INT < 33) return
        val preferences = prefs(app)
        val old = preferences.getString(KEY, null) ?: return
        val manager = app.getSystemService(LocaleManager::class.java)
        val tag = AppLanguage.from(old).tag
        if (manager.applicationLocales.isEmpty && tag.isNotEmpty()) {
            try {
                manager.applicationLocales = LocaleList.forLanguageTags(tag)
            } catch (_: SecurityException) {
                // A managed device may disallow changes. Never block startup during an OS upgrade.
                return
            }
        }
        preferences.edit().remove(KEY).apply()
    }

    fun choose(screen: Screen, choice: AppLanguage) {
        if (choice == selected(screen)) return
        if (Build.VERSION.SDK_INT >= 33) {
            val manager = screen.getSystemService(LocaleManager::class.java)
            manager.applicationLocales = LocaleList.forLanguageTags(choice.tag)
            return
        }
        val preferences = prefs(screen).edit()
        if (choice == AppLanguage.SYSTEM) preferences.remove(KEY) else preferences.putString(KEY, choice.tag)
        preferences.apply()
        AppText.bind(localized(screen.applicationContext))
        windows.keys.toList().forEach { if (!it.isDestroyed && !it.isFinishing) it.recreate() }
    }
}

internal fun MainActivity.languageOption(actions: Actions) {
    val current = Languages.selected(this)
    val title = msg(R.string.language)
    // Keep an English landmark so users can always undo an unfamiliar selection.
    val heading = if (title == "Language") title else "$title · Language"
    actions.option(Glyph.WEB, heading, current.label()) {
        val options = AppLanguage.entries
        val dialog = AlertDialog.Builder(this)
            .setTitle(msg(R.string.app_language))
            .setSingleChoiceItems(options.map { it.label() }.toTypedArray(), current.ordinal) { d, index ->
                d.dismiss()
                try {
                    Languages.choose(this, options[index])
                } catch (_: SecurityException) {
                    toast(msg(R.string.language_failed))
                }
            }
            .setNegativeButton(msg(R.string.cancel), null)
            .show()
        if (tv) {
            dialog.listView.requestFocus()
            dialog.listView.setSelection(current.ordinal)
        }
    }
}
