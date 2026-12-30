package cn.duoshelf

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo

/** QA only: keep the independent post-download checksum pass in the foreground. */
class VerificationService : Service() {
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("verify","合成数据自检",NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this,"verify").setSmallIcon(R.drawable.ic_transfer)
            .setContentTitle("双栖文件 · 传输与校验测试").setContentText("只处理测试包自己的合成文件")
            .setOngoing(true).build()
        if (android.os.Build.VERSION.SDK_INT >= 29) startForeground(97,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(97,notification)
        return START_NOT_STICKY
    }
}
