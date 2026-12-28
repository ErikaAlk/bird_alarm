package com.birdalarm.bird_alarm

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * 批量下载期间的前台服务：退到后台或熄屏后保持网络和 CPU 可用，在通知里显示总进度。
 * 下载本身由 [AvailableBirds] 在 [Store.scope] 中执行。
 */
class BirdDownloadService : Service() {
    companion object {
        private const val NOTIFICATION_ID = 1019
        private const val STOP = "com.birdalarm.bird_alarm.STOP_DOWNLOADS"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, BirdDownloadService::class.java))
        }
    }

    private val scope = MainScope()
    private var updates: Job? = null
    private var latestStart = 0
    private lateinit var notifier: DownloadNotifier
    private lateinit var wakeLock: PowerManager.WakeLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifier = DownloadNotifier(this)
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bird_alarm:download")
        wakeLock.setReferenceCounted(false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        if (intent?.action == STOP) {
            AvailableBirds.stop()
            if (!AvailableBirds.running) stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notification(AvailableBirds.progress.value ?: BatchProgress(0, 0, "正在准备")))
        // 与系统给 dataSync 前台服务的每日时长一致
        wakeLock.acquire(TimeUnit.HOURS.toMillis(6))
        updates?.cancel()
        updates = scope.launch {
            AvailableBirds.progress.collect { progress ->
                if (progress != null) {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(progress))
                } else {
                    if (!AvailableBirds.stoppedByUser) notifier.finish("当地鸟鸣下载", AvailableBirds.batchStatus, timeoutMs = null)
                    stopSelf(latestStart)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 起，dataSync 前台服务每天最多运行 6 小时，到时必须立即停止。 */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AvailableBirds.interrupt()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun notification(progress: BatchProgress): Notification {
        val stop = PendingIntent.getService(this, NOTIFICATION_ID, Intent(this, BirdDownloadService::class.java).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, DownloadNotifier.CHANNEL_ID)
            .setContentTitle("正在下载当地鸟鸣")
            .setContentText(progress.text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(notifier.openApp)
            .setProgress(progress.total, progress.done, progress.total == 0)
            .addAction(Notification.Action.Builder(null as Icon?, "停止", stop).build())
        AlarmReceiver.requestPromotedOngoing(builder)
        if (Build.VERSION.SDK_INT >= 36 && progress.total > 0) builder.setShortCriticalText("${progress.done}/${progress.total}")
        return builder.build()
    }
}
