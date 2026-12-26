package dev.asl.ng

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent

/** Keep the one-shot volume write and verification together until cleanup. */
class WebTrialService : Service() {
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = "container-test"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "容器验收", NotificationManager.IMPORTANCE_LOW))
        startForeground(18763, Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("ASL2 · 正在验证 Docker 网络和数据卷")
            .setContentText("项目清理后自动结束").setOngoing(true).build())
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int) { stopSelf(startId) }
}
