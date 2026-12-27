package cn.k90.smb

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
            confirm("允许安装更新", "请在系统设置中允许双栖文件安装应用。返回这里后，再点一次「安装更新」确认。", "去设置") {
                val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:$packageName"))
                runCatching { startActivity(settings) }.onFailure { toast("系统未提供此设置，请通过 GitHub 下载并手动安装") }
            }
            return
        }
        checking = true
        statusLine?.text = "正在验证安装包…"
        async({ ApkTrust.verify(this, Updates.apk(this,target),target) }) { result ->
            checking = false
            if (!active) return@async
            if (result.isFailure) {
                Updates.apk(this,target).delete()
                render()
                toast("更新包已变化或签名不匹配，请重新下载")
                return@async
            }
            val uri = UpdateFile.uri(this,target)
            val action = Intent(Intent.ACTION_VIEW).setDataAndType(uri,UpdateFile.MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { startActivity(action) }
                .onFailure { toast("设备没有可用的安装程序，请从 GitHub 手动安装") }
        }
    }

    private fun licenses() = actions("开源许可") {
        val titles = linkedMapOf(
            "Components" to "双栖文件与第三方组件",
            "Apache-2.0" to "Apache License 2.0",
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
            .onFailure { toast("请在浏览器打开 github.com/" + Release.REPO) }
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
        page.put(heading("版本与更新","双栖文件  ·  DuoShelf"))
        page.put(panel(hero).apply {
            put(label("已安装",13,pale))
            put(label(current.versionName.orEmpty(),26,android.graphics.Color.WHITE,true),top=7)
            statusLine = label(Updates.status.ifEmpty {
                if (target != null) "新版本 " + target.name + " 可用"
                else if (last == 0L) "还没有检查过更新" else "最近检查  " + DateFormat.getDateTimeInstance().format(Date(last))
            },13,bright,true)
            put(statusLine!!,top=10)
        },top=13)
        if (target != null) page.put(panel().apply {
            put(label("双栖文件 " + target.name,18,ink,true))
            put(label("GitHub Releases   ·   " + formatSize(target.size),13,muted),top=6)
            if (target.notes.isNotBlank()) put(label(target.notes,14,ink),top=12)
            val ready = Updates.ready(ctx,target)
            put(button(if (ready) "安装更新" else "下载更新包") {
                if (ready) install(target) else begin(target)
            }.apply { isEnabled = !Updates.busy && !checking },top=15)
        },top=12)
        page.put(button(if (Updates.busy) "正在处理…" else "检查更新",target == null) { begin() }
            .apply { isEnabled = !Updates.busy && !checking },top=14)
        page.put(panel().apply {
            put(toggle("自动检查更新", enabled) {
                prefs.edit().putBoolean("enabled",it).apply()
                Updates.schedule(ctx)
                render()
            })
            put(toggle("自动下载更新包", Updates.prefetch(ctx)) {
                prefs.edit().putBoolean("prefetch",it).apply()
            }.apply { isEnabled = enabled; alpha = if (enabled) 1f else .45f })
            put(label("自动检查和下载每天在非计费网络进行。只访问本项目的 GitHub 发布页，不发送账号和文件信息。验证签名后由你确认安装。",13,muted),top=9)
        },top=13)
        page.put(actionRow(Glyph.WEB,"GitHub 源码",Release.REPO) { browser("") },top=8)
        page.put(actionRow(Glyph.OPEN,"发行记录","查看所有版本") { browser("/releases") })
        page.put(actionRow(Glyph.INFO,"开源许可","离线查看第三方组件和许可声明") { licenses() })
        page.gap(12)
        display(scroll(page),compact=true)
    }
}
