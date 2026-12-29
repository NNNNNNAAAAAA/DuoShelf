package cn.k90.smb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
internal fun PackageInfo.buildNumber(): Long = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

internal object ApkTrust {
    @Suppress("DEPRECATION")
    private val flags: Int get() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun certificates(info: PackageInfo): Set<String> {
        val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return signers.orEmpty().map { sha256().digest(it.toByteArray()).hex() }.toSet()
    }

    fun installed(context: Context): PackageInfo =
        context.packageManager.getPackageInfo(context.packageName, flags)

    fun verify(context: Context, apk: File, release: Release, installed: PackageInfo = installed(context)) {
        require(ReleaseClient.matches(apk, release))
        val candidate = requireNotNull(context.packageManager.getPackageArchiveInfo(apk.path,flags))
        require(candidate.packageName == context.packageName && candidate.packageName == installed.packageName)
        require(candidate.buildNumber() == release.code.toLong() && candidate.versionName == release.name)
        require(candidate.buildNumber() > installed.buildNumber())
        require((requireNotNull(candidate.applicationInfo).flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0)
        val current = certificates(installed)
        require(current.isNotEmpty() && current == certificates(candidate))
    }
}

/** No GitHub token. The check is independent of every saved file server and account. */
internal object Updates {
    private const val JOB = 3281
    private const val NOTICE = 3282
    private const val CHANNEL = "updates"
    private val interval = TimeUnit.HOURS.toMillis(24)
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile var busy = false
        private set
    // Resolve the current status when displayed, including after a language change.
    @Volatile private var statusText: () -> String = { "" }
    val status: String get() = statusText()
    private fun report(id: Int, vararg args: Any) {
        statusText = { msg(id, *args) }
    }
    @Volatile var revision = 0L
        private set

    fun prefs(ctx: Context) = ctx.getSharedPreferences("updates",Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("enabled",true)
    fun prefetch(ctx: Context) = prefs(ctx).getBoolean("prefetch",true)
    fun cached(ctx: Context) = prefs(ctx).getString("release",null)?.let { json ->
        runCatching { Release.parse(json) }.getOrNull()
    }
    fun offered(ctx: Context): Release? = cached(ctx)?.takeIf { it.code > ApkTrust.installed(ctx).buildNumber() }
    fun apk(ctx: Context, release: Release) = File(File(ctx.cacheDir,"updates"), release.filename)
    fun ready(ctx: Context, release: Release) = apk(ctx,release).let { it.isFile && it.length() == release.size }
    private fun unmetered(ctx: Context) = runCatching {
        val network = ctx.getSystemService(ConnectivityManager::class.java)
        network.activeNetwork != null && !network.isActiveNetworkMetered
    }.getOrDefault(false)

    fun schedule(ctx: Context) {
        if (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) return
        val scheduler = ctx.getSystemService(JobScheduler::class.java)
        if (!enabled(ctx)) {
            scheduler.cancel(JOB)
            ctx.getSystemService(NotificationManager::class.java).cancel(NOTICE)
            return
        }
        runCatching {
            if (scheduler.getPendingJob(JOB) == null)
                scheduler.schedule(JobInfo.Builder(JOB,ComponentName(ctx,UpdateJob::class.java))
                    .setPeriodic(interval).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresBatteryNotLow(true).build())
        }
        val last = prefs(ctx).getLong("attempt",0)
        if (System.currentTimeMillis() - last !in 0 until interval && unmetered(ctx)) start(ctx)
    }

    private fun announce(ctx: Context, release: Release) {
        val notices = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return
        if (!notices.areNotificationsEnabled()) return
        notices.createNotificationChannel(NotificationChannel(CHANNEL,msg(R.string.updates),NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(ctx,NOTICE,Intent(ctx,UpdateActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val label = if (ready(ctx,release)) msg(R.string.verified_install) else msg(R.string.tap_updates)
        notices.notify(NOTICE,Notification.Builder(ctx,CHANNEL).setSmallIcon(R.drawable.ic_transfer)
            .setContentTitle(msg(R.string.app_version_available, release.name)).setContentText(label)
            .setContentIntent(open).setAutoCancel(true).build())
    }

    @Synchronized
    fun start(context: Context, manual: Boolean = false, download: Release? = null,
              finished: () -> Unit = {}): Boolean {
        if (busy) return false
        val ctx = context.applicationContext
        if (!manual && !enabled(ctx)) return false
        busy = true
        report(if (download == null) R.string.checking_updates else R.string.preparing_update)
        revision++
        worker.execute {
            var stage = if (download == null) 0 else 1
            try {
                val settings = prefs(ctx)
                val old = cached(ctx)
                val target = download ?: run {
                    settings.edit().putLong("attempt",System.currentTimeMillis()).apply()
                    ReleaseClient.latest().also {
                        settings.edit().putString("release",it.json()).putLong("success",System.currentTimeMillis()).apply()
                    }
                }
                val installed = ApkTrust.installed(ctx)
                val directory = File(ctx.cacheDir,"updates")
                val file = apk(ctx,target)
                directory.listFiles().orEmpty().filter {
                    it.isFile && it.name.matches(Regex("(?:incoming-)?DuoShelf-[0-9.]+\\.apk(\\.part)?")) &&
                        (it != file || installed.buildNumber() >= target.code)
                }.forEach { it.delete() }
                if (target.code <= installed.buildNumber()) {
                    report(R.string.up_to_date)
                    ctx.getSystemService(NotificationManager::class.java).cancel(NOTICE)
                } else {
                    val auto = enabled(ctx) && prefetch(ctx) && unmetered(ctx)
                    val previouslyReady = ready(ctx,target)
                    if (download != null || auto || previouslyReady) {
                        stage = 1
                        if (!previouslyReady || !ReleaseClient.matches(file,target)) {
                            check(directory.isDirectory || directory.mkdirs())
                            val temp = File(directory,"incoming-" + target.filename)
                            try {
                                ReleaseClient.download(target,temp) {
                                    report(R.string.update_downloading, it * 100 / target.size)
                                }
                                stage = 2
                                report(R.string.checking_signature)
                                ApkTrust.verify(ctx,temp,target,installed)
                                check(temp.renameTo(file))
                            } finally { temp.delete() }
                        } else {
                            stage = 2
                            try { ApkTrust.verify(ctx,file,target,installed) } catch (e: Exception) {
                                file.delete()
                                throw e
                            }
                        }
                        report(R.string.signature_verified)
                    } else report(R.string.new_version_found, target.name)
                    if (!manual && enabled(ctx) && (old?.code != target.code || !previouslyReady && ready(ctx,target)))
                        runCatching { announce(ctx,target) }
                }
            } catch (_: Exception) {
                report(when (stage) {
                    0 -> R.string.update_check_failed
                    1 -> R.string.update_download_failed
                    else -> R.string.update_rejected
                })
            } finally {
                busy = false
                revision++
                finished()
            }
        }
        return true
    }
}

class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean =
        Updates.start(this) { jobFinished(params,false) }
    override fun onStopJob(params: JobParameters) = false
}
