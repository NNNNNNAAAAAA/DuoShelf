package cn.duoshelf

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Switch
import android.widget.TextView
import java.io.File
import java.io.FileNotFoundException
import java.text.DateFormat
import java.util.Date

/** The installer only gets the exact, verified cache entry. No directory is shared. */
class UpdateFile : ContentProvider() {
    companion object {
        const val MIME = "application/vnd.android.package-archive"
        internal fun uri(ctx: Context, target: Release) = Uri.Builder().scheme("content")
            .authority(ctx.packageName + ".updates").appendPath(target.digest).appendPath(target.filename).build()
    }
    private fun resolve(uri: Uri): File {
        val ctx = requireNotNull(context)
        val current = Updates.offered(ctx) ?: throw FileNotFoundException()
        if (uri != Companion.uri(ctx,current) || !Updates.ready(ctx,current)) throw FileNotFoundException()
        return Updates.apk(ctx,current)
    }
    override fun onCreate() = true
    override fun getType(uri: Uri) = MIME
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        return ParcelFileDescriptor.open(resolve(uri),ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?,
                       sortOrder: String?): MatrixCursor {
        val file = resolve(uri)
        return MatrixCursor(projection ?: arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)).apply {
            newRow().add(OpenableColumns.DISPLAY_NAME,file.name).add(OpenableColumns.SIZE,file.length())
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
}

class UpdateActivity : Screen() {
    private var observed = -1L
    private var statusLine: TextView? = null
    private var checking = false

    companion object {
        fun open(ctx: Context) { ctx.startActivity(Intent(ctx,UpdateActivity::class.java)) }
    }
    override fun onStart() {
        super.onStart()
        render()
        handler.post(poll)
    }
    override fun onStop() {
        handler.removeCallbacks(poll)
        super.onStop()
    }
    override fun back() = finish()

    private val poll = object: Runnable {
        override fun run() {
            if (!active) return
            if (Updates.revision != observed) render()
            else if (Updates.busy) statusLine?.text = Updates.status
            handler.postDelayed(this,450)
        }
    }

    private fun begin(target: Release? = null) {
        if (!checking && Updates.start(this,true,target)) render()
    }

    private fun install(target: Release) {
        if (checking || Updates.busy) return
        if (!packageManager.canRequestPackageInstalls()) {
            confirm(msg(R.string.allow_updates), msg(R.string.install_permission), msg(R.string.go_settings)) {
                val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:$packageName"))
                runCatching { startActivity(settings) }.onFailure { toast(msg(R.string.install_settings_missing)) }
            }
            return
        }
        checking = true
        statusLine?.text = msg(R.string.checking_package)
        async({ ApkTrust.verify(this, Updates.apk(this,target),target) }) { result ->
            checking = false
            if (!active) return@async
            if (result.isFailure) {
                Updates.apk(this,target).delete()
                render()
                toast(msg(R.string.package_changed))
                return@async
            }
            val uri = UpdateFile.uri(this,target)
            val action = Intent(Intent.ACTION_VIEW).setDataAndType(uri,UpdateFile.MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { startActivity(action) }
                .onFailure { toast(msg(R.string.installer_missing)) }
        }
    }

    private fun licenses() = actions(msg(R.string.licenses)) {
        val titles = linkedMapOf(
            "Components" to msg(R.string.license_components),
            "Apache-2.0" to "Apache License 2.0",
            "commonmark" to "CommonMark · GFM",
            "smbj-rpc" to "Rapid7 SMBJ-RPC",
            "jsch" to "JSch · JZlib · jBCrypt",
            "bcprov-jdk18on" to "Bouncy Castle",
            "unrar5j" to "Unrar5j · libarchive",
            "commons-compress" to "Commons Compress",
            "commons-codec" to "Commons Codec",
            "commons-io" to "Commons IO",
            "commons-lang3" to "Commons Lang",
            "commons-net" to "Commons Net",
            "mbassador" to "MBassador",
            "okhttp" to "OkHttp · Public Suffix List",
            "slf4j-api" to "SLF4J"
        )
        for ((key, title) in titles) option(Glyph.FILE,title) {
            val text = assets.open("open-source/$key.txt").bufferedReader().use { it.readText() }
            actions(title) {
                root.put(ui.label(text,14,ui.ink).apply { pad(9,8) })
            }
        }
    }

    private fun browser(path: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(Release.SITE + path))) }
            .onFailure { toast(msg(R.string.open_github, Release.REPO)) }
    }

    @Suppress("DEPRECATION")
    private fun toggle(title: String, on: Boolean, change: (Boolean) -> Unit) = Switch(this).apply {
        text = title
        textSize = 15f
        setTextColor(ui.ink)
        minimumHeight = dp(50)
        isChecked = on
        isFocusable = true
        background = ui.ripple(android.graphics.Color.TRANSPARENT,12)
        pad(6,5)
        setOnCheckedChangeListener { _, value -> change(value) }
    }

    private fun render(): Unit = with(ui) {
        observed = Updates.revision
        val current = ApkTrust.installed(ctx)
        val target = Updates.offered(ctx)
        val prefs = Updates.prefs(ctx)
        val last = prefs.getLong("success",0)
        val enabled = Updates.enabled(ctx)
        val page = page()
        page.put(heading(msg(R.string.version_updates),msg(R.string.app_brand)))
        page.put(panel(hero).apply {
            put(label(msg(R.string.installed),13,pale))
            put(label(current.versionName.orEmpty(),26,android.graphics.Color.WHITE,true),top=7)
            put(label(current.packageName,13,pale),top=4)
            statusLine = label(Updates.status.ifEmpty {
                if (target != null) msg(R.string.version_available, target.name)
                else if (last == 0L) msg(R.string.never_checked) else msg(R.string.last_check, DateFormat.getDateTimeInstance(DateFormat.DEFAULT, DateFormat.SHORT, AppText.locale).format(Date(last)))
            },13,bright,true)
            put(statusLine!!,top=10)
        },top=13)
        if (target != null) page.put(panel().apply {
            put(label(msg(R.string.app_name) + " " + target.name,18,ink,true))
            put(label("GitHub Releases   ·   " + formatSize(target.size),13,muted),top=6)
            if (target.notes.isNotBlank()) put(label(target.notes,14,ink),top=12)
            val ready = Updates.ready(ctx,target)
            put(button(if (ready) msg(R.string.install_update) else msg(R.string.download_update)) {
                if (ready) install(target) else begin(target)
            }.apply { isEnabled = !Updates.busy && !checking },top=15)
        },top=12)
        page.put(button(if (Updates.busy) msg(R.string.processing) else msg(R.string.check_updates),target == null) { begin() }
            .apply { isEnabled = !Updates.busy && !checking },top=14)
        page.put(panel().apply {
            put(toggle(msg(R.string.auto_check), enabled) {
                prefs.edit().putBoolean("enabled",it).apply()
                Updates.schedule(ctx)
                render()
            })
            put(toggle(msg(R.string.auto_download), Updates.prefetch(ctx)) {
                prefs.edit().putBoolean("prefetch",it).apply()
            }.apply { isEnabled = enabled; alpha = if (enabled) 1f else .45f })
            put(label(msg(R.string.update_privacy),13,muted),top=9)
        },top=13)
        page.put(actionRow(Glyph.WEB,msg(R.string.github_source),Release.REPO) { browser("") },top=8)
        page.put(actionRow(Glyph.OPEN,msg(R.string.releases),msg(R.string.all_releases)) { browser("/releases") })
        page.put(actionRow(Glyph.INFO,msg(R.string.licenses),msg(R.string.licenses_offline)) { licenses() })
        page.gap(12)
        display(scroll(page),compact=true)
    }
}
