package com.birdalarm.bird_alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.delay

// 鸟鸣下载进度通知：下载期间是「常驻 + 进度条」的通知，并在 Android 16 上请求提级为
// Live Update（状态栏胶囊 / 锁屏常驻），下完自动收起。通知 id 与闹钟那几条（1001 响铃、
// 1010 倒计时、1011 已守护）错开，互不覆盖。
class DownloadNotifier(private val context: Context) {
    companion object {
        const val CHANNEL_ID = "bird_alarm_download"
        private const val NOTIFICATION_ID = 1013
        private const val CONTENT_REQUEST_CODE = 1014
        private const val PROGRESS_TIMEOUT_MS = 60_000L

        fun clearInterrupted(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.activeNotifications.any { it.id == NOTIFICATION_ID && it.isOngoing && it.notification.channelId == CHANNEL_ID }) {
                manager.cancel(NOTIFICATION_ID)
            }
        }
    }

    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private var current: Notification? = null
    private var updatedAt = 0L
    internal val openApp = PendingIntent.getActivity(
        context,
        CONTENT_REQUEST_CODE,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    init {
        val channel = NotificationChannel(CHANNEL_ID, "鸟鸣下载", NotificationManager.IMPORTANCE_LOW).apply {
            description = "下载鸟鸣时的进度提示"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    // progress < 0 表示进度未知（例如正在转码），显示不确定进度条。
    fun update(title: String, text: String, progress: Int) {
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setTimeoutAfter(PROGRESS_TIMEOUT_MS)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openApp)
        if (progress < 0) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setProgress(100, progress.coerceIn(0, 100), false)
        }
        // 常驻 + 进度条的通知才有资格被提级成 Live Update；低版本上这个 extra 会被忽略。
        AlarmReceiver.requestPromotedOngoing(builder)
        if (Build.VERSION.SDK_INT >= 36 && progress >= 0) {
            // 状态栏胶囊上显示的极短文本（Live Update 的「一眼信息」），这里放百分比。
            builder.setShortCriticalText("${progress.coerceIn(0, 100)}%")
        }
        postProgress(builder.build())
    }

    @Synchronized
    private fun postProgress(notification: Notification) {
        notificationManager.notify(NOTIFICATION_ID, notification)
        current = notification
        updatedAt = SystemClock.elapsedRealtime()
    }

    // 接收未知长度的音频或长时间转码时，进度值可能一直不变。
    suspend fun keepVisible() {
        while (true) {
            delay(PROGRESS_TIMEOUT_MS / 3)
            synchronized(this) {
                val notification = current ?: return
                if (SystemClock.elapsedRealtime() - updatedAt >= PROGRESS_TIMEOUT_MS / 3) postProgress(notification)
            }
        }
    }

    // 下载结束：换成一条普通（可滑掉）的完成/失败提示，不再常驻。timeoutMs 为 null 时保留到用户查看。
    @Synchronized
    fun finish(title: String, text: String, timeoutMs: Long? = 8_000) {
        current = null
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openApp)
        if (timeoutMs != null) builder.setTimeoutAfter(timeoutMs)
        notificationManager.notify(NOTIFICATION_ID, builder.build())
    }

}
