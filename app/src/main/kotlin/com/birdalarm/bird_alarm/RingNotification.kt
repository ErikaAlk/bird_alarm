package com.birdalarm.bird_alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

internal const val REPLACE_PENDING = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

/** 通知和状态栏闹钟图标打开应用时使用，只查看，不进入响铃页。 */
internal fun openAppIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

/**
 * 由应用内响铃页接管屏幕。Android 14 起限制后台启动界面，标志必须齐全，
 * 接收器、响铃服务和全屏通知都从这里取。
 */
internal fun ringPageIntent(context: Context): Intent =
    openAppIntent(context).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT).putExtra("launch_alarm", true)

/** 后台启动界面可能被系统拦截，这时由响铃通知的全屏意图显示响铃页，响铃不能因此中断。 */
internal fun showRingPage(context: Context) {
    runCatching { context.startActivity(ringPageIntent(context)) }
}

internal fun openAppPendingIntent(context: Context, requestCode: Int): PendingIntent =
    PendingIntent.getActivity(context, requestCode, openAppIntent(context), REPLACE_PENDING)

/** 创建在锁屏上完整显示内容的通知渠道，并返回通知管理器。 */
internal fun publicChannel(
    context: Context, id: String, name: String, importance: Int, about: String,
    customize: NotificationChannel.() -> Unit,
): NotificationManager = context.getSystemService(NotificationManager::class.java).also { manager ->
    manager.createNotificationChannel(NotificationChannel(id, name, importance).apply {
        description = about
        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        customize()
    })
}

/** 响铃服务的前台通知。三种状态共用一个编号和渠道，后发出的替换先发出的。 */
internal class RingNotification(private val service: AlarmSoundService) {
    /** 服务没有需要继续的工作，满足前台服务要求后随即停止。 */
    fun idle(): Notification = base("鸟瘾闹钟已就绪", "没有正在响的闹钟")
        .setCategory(Notification.CATEGORY_STATUS)
        .setContentIntent(openAppPendingIntent(service, OPEN_REQUEST))
        .build()

    /** [endsAt] 是测试闹钟响铃的系统时间，[cancel] 取消这一次测试。 */
    fun testing(endsAt: Long, cancel: Intent): Notification = base("测试闹钟", "倒计时结束后响铃")
        .setCategory(Notification.CATEGORY_STATUS)
        .setContentIntent(openAppPendingIntent(service, OPEN_REQUEST))
        .setWhen(endsAt).setUsesChronometer(true).setChronometerCountDown(true)
        .addAction(
            android.R.drawable.ic_menu_close_clear_cancel, "取消测试",
            PendingIntent.getService(service, CANCEL_TEST_REQUEST, cancel, PendingIntent.FLAG_IMMUTABLE),
        )
        .build()

    /** 关闭和贪睡只在响铃时提供，并请求显示为 Live Update。锁屏时由全屏意图打开响铃页。 */
    fun ringing(): Notification {
        val prefs = nativePrefs(service)
        val text = if (prefs.getBoolean(QUIZ, false)) "可以直接关闭闹钟或贪睡"
            else "正在叫的是“${BirdAlarmAssets.cnNameFor(service, AlarmControl.ringingAsset(service))}”"
        val page = PendingIntent.getActivity(service, OPEN_REQUEST, ringPageIntent(service), REPLACE_PENDING)
        return base("🐦 鸟儿叫你起床了", text)
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(page).setFullScreenIntent(page, true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel, "关闭",
                roundAction(STOP_REQUEST, AlarmSoundService.ACTION_STOP),
            )
            .addAction(
                android.R.drawable.ic_lock_idle_alarm, "贪睡 ${AlarmSoundService.SNOOZE_MINUTES} 分钟",
                roundAction(SNOOZE_REQUEST, AlarmSoundService.ACTION_SNOOZE),
            )
            .also(AlarmReceiver::requestPromotedOngoing)
            .build()
    }

    private fun roundAction(requestCode: Int, action: String): PendingIntent =
        PendingIntent.getService(service, requestCode, AlarmSoundService.roundIntent(service, action), REPLACE_PENDING)

    private fun base(title: String, text: String): Notification.Builder {
        publicChannel(
            service, AlarmSoundService.CHANNEL_ID, "鸟瘾闹钟响铃", NotificationManager.IMPORTANCE_HIGH, "到点响铃时的提醒",
        ) {
            // 鸟鸣由播放器负责。系统通知音会占用音频焦点并压低开头的鸟鸣。
            setSound(null, null)
        }
        return Notification.Builder(service, AlarmSoundService.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title).setContentText(text).setTicker(title)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true).setShowWhen(true)
    }

    private companion object {
        const val OPEN_REQUEST = 1002
        const val STOP_REQUEST = 1003
        const val SNOOZE_REQUEST = 1006
        const val CANCEL_TEST_REQUEST = 1019
    }
}
