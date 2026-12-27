package cn.k90.smb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.TimeUnit

/** The only handoff is an in-process reference. Credentials never cross Binder. */
class TransferService : Service() {
    companion object {
        private const val CHANNEL = "downloads"
        private const val ID = 90
        private const val PAUSE = "cn.k90.smb.PAUSE"
        @Volatile internal var current: TransferJob? = null
            private set

        @Synchronized
        internal fun start(context: Context, request: TransferRequest) {
            check(current?.running != true) { "已有任务运行中" }
            current = TransferJob(request)
            try {
                context.startForegroundService(Intent(context, TransferService::class.java))
            } catch (e: Exception) {
                current = null
                throw e
            }
        }

        @Synchronized
        fun dismiss() {
            if (current?.running != true) current = null
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var active: TransferJob? = null
    private val notices by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notices.createNotificationChannel(NotificationChannel(CHANNEL, "传输进度", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(job: TransferJob): Notification {
        val p = job.view()
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, TransferActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val pause = PendingIntent.getService(this, 1, Intent(this, TransferService::class.java).setAction(PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val label = when (p.phase) {
            Phase.COPYING, Phase.PROBING -> speed(p.rate) + " MB/s   ·   " +
                if (p.total > 0) "剩余 " + eta(p.total - p.done, p.rate) else formatSize(p.done)
            Phase.VERIFYING, Phase.CHECKPOINT -> formatSize(p.done) + " / " + formatSize(p.total)
            else -> p.info.ifEmpty { "双栖文件" }
        }
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_transfer)
            .setContentTitle(job.phaseTitle(p) + " · " + job.request.name)
            .setContentText(label)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(1000, (1000 * p.fraction).toInt(), p.total == 0L)
        if (!p.phase.terminal && p.phase !in setOf(Phase.PUBLISHING, Phase.REMOVING) && !job.request.benchmark) {
            builder.addAction(Notification.Action.Builder(null, if (job.control.holding) "继续" else "暂停", pause).build())
        }
        return builder.build()
    }

    private val refresh = object : Runnable {
        override fun run() {
            val job = active ?: return
            if (job.running) {
                notices.notify(ID, notification(job))
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == PAUSE) {
            active?.pause()
            if (active == null) stopSelf()
            return START_NOT_STICKY
        }
        val job = current
        if (job == null || !job.running) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (active === job) return START_NOT_STICKY
        active = job
        if (android.os.Build.VERSION.SDK_INT >= 29)
            startForeground(ID, notification(job), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ID, notification(job))
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, 1000)
        val wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DuoShelf:Transfer")
        wake.acquire(TimeUnit.HOURS.toMillis(6))
        Thread({
            try {
                job.run(DownloadStore(this))
                if (job.view().phase in setOf(Phase.COMPLETE, Phase.RETAINED)) {
                    runCatching { History(this).add(job) }
                }
            } finally {
                if (wake.isHeld) wake.release()
                handler.post {
                    FileClipboard.filesChanged()
                    if (active === job) {
                        active = null
                        handler.removeCallbacks(refresh)
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }, "DuoShelf-transfer").start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        active?.let { it.control.stop(if (it.request is BatchRequest) Stop.CANCEL else Stop.PAUSE) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        active?.let { it.control.stop(if (it.request is BatchRequest) Stop.CANCEL else Stop.PAUSE) }
        handler.removeCallbacks(refresh)
        super.onDestroy()
    }
}
