package com.birdalarm.bird_alarm

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val now = System.currentTimeMillis()
        val prefs = nativePrefs(context)
        val regularAt = readUpcomingTriggers(context).firstOrNull() ?: 0L
        val snoozeAt = prefs.getLong(AlarmSoundService.SNOOZE_UNTIL, 0L)
        // 覆盖安装后系统可能仍持有 2.0.3 的广播，只接收已经到点的那一轮。
        val legacy = intent.action == null && !intent.hasExtra(EXTRA_TRIGGER_AT) && intent.getBooleanExtra("launch_alarm", false)
        val snooze = if (legacy) snoozeAt in 1..now else intent.getBooleanExtra(EXTRA_SNOOZE, false)
        val expected = if (snooze) snoozeAt else regularAt
        val at = if (legacy) expected else intent.getLongExtra(EXTRA_TRIGGER_AT, 0L)
        when (intent.action) {
            ACTION_PRE_ALARM -> {
                if (matchesAlarm(at, expected, now, countdown = true) && at - now <= PRE_ALARM_LEAD_MILLIS) {
                    showCountdownNotification(context, at)
                }
                return
            }
            ACTION_CANCEL_UPCOMING -> {
                if (!matchesPendingAlarm(at, expected)) return
                if (snooze) return cancelSnooze(context)
                val ids = AlarmControl.groupAt(context, at)
                val requested = intent.data?.getQueryParameters("alarm").orEmpty().toSet()
                if (requested != ids) return
                cancelUpcoming(context, at, ids)
                if (readUpcomingTriggers(context).size <= 3) refreshQueue(context)
                return
            }
            null -> if (!matchesAlarm(at, expected, now, countdown = false)) return
            else -> return
        }

        val regularTrigger = regularTriggerForRing(snooze, regularAt, now)
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (regularTrigger != null) {
            val manager = context.getSystemService(AlarmManager::class.java)
            listOf(1001, 1004).forEach { manager.cancel(alarmBroadcastPendingIntent(context, it)) }
            notifications.cancel(COUNTDOWN_NOTIFICATION_ID)
        }
        cancelSnooze(context)
        notifications.cancel(MainActivity.GUARD_NOTIFICATION_ID)
        val source = if (regularTrigger == null) prefs.getString(AlarmControl.ACTIVE_ID, null) else
            org.json.JSONObject(prefs.getString(AlarmControl.SOURCES, "{}")!!).optStringOrNull(regularTrigger.toString())
        prefs.edit()
            .putString(AlarmControl.ACTIVE_ID, source)
            .putBoolean("launch_alarm", true)
            .putLong(AlarmControl.LAST_TRIGGER, now)
            .apply()

        // 先确定鸟鸣供响铃页显示。后台广播阶段申请音频焦点会被系统拒绝。
        NativeAlarmPlayer.ensureRingingAsset(context)

        val serviceRequested = try {
            val soundIntent = Intent(context, AlarmSoundService::class.java)
                .setAction(AlarmSoundService.ACTION_RING)
                .setData(ringActionUri(context))
            context.startForegroundService(soundIntent) != null
        } catch (_: Exception) {
            false
        }
        val fullScreen = prepareAlarmWake(context, "bird_alarm:alarm_wake", postingNotification = serviceRequested)
        if (!serviceRequested) NativeAlarmPlayer.start(context)

        // 响铃通知统一由 AlarmSoundService 负责（含全屏意图 + 关闭/贪睡动作），这里不再
        // 单独 notify(1001)，避免抢同一 id。锁屏/息屏时尝试直接拉起全屏响铃页——targetSdk 36 上
        // 后台 startActivity 多半被 BAL 拦掉（已 try/catch 吞掉），真正的全屏兜底靠响铃通知的
        // setFullScreenIntent + MainActivity 的 showWhenLocked；亮屏已解锁时只用通知，不打断用户。
        if (fullScreen) {
            try {
                context.startActivity(fullScreenAlarmIntent(context))
            } catch (_: Exception) {
            }
        }

        // 仅贪睡到点时，正式闹钟和倒计时仍在等待。撤销后重排会推迟几秒内即将响起的闹钟。
        if (regularTrigger != null) {
            armNextUpcoming(context, now)
            if (readUpcomingTriggers(context).size <= 3) refreshQueue(context)
        }
    }

    companion object {
        const val ACTION_PRE_ALARM = "com.birdalarm.bird_alarm.PRE_ALARM"
        const val ACTION_CANCEL_UPCOMING = "com.birdalarm.bird_alarm.CANCEL_UPCOMING"
        const val EXTRA_TRIGGER_AT = "trigger_at"
        const val EXTRA_SNOOZE = "snooze"
        const val SNOOZE_NOTIFICATION_ID = 1017
        const val PRE_ALARM_REQUEST_CODE = 1007
        const val CANCEL_REQUEST_CODE = 1008
        const val COUNTDOWN_CONTENT_REQUEST_CODE = 1009
        const val COUNTDOWN_NOTIFICATION_ID = 1010
        const val COUNTDOWN_CHANNEL_ID = "bird_alarm_countdown"
        const val PRE_ALARM_LEAD_MILLIS = 10 * 60 * 1000L

        // 冷启动由引擎恢复排程。进程仍在时，只在通知受阻后补发，避免重新显示用户主动划掉的通知。
        private var countdownBlocked = false

        private fun NotificationManager.countdownEnabled() = areNotificationsEnabled() &&
            getNotificationChannel(COUNTDOWN_CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE

        fun refreshCountdownAccess(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.countdownEnabled()) {
                countdownBlocked = true
                return
            }
            if (!countdownBlocked) return
            countdownBlocked = false
            val active = manager.activeNotifications.map { it.id }
            val now = System.currentTimeMillis()
            val regular = readUpcomingTriggers(context).firstOrNull()
            val snooze = nativePrefs(context).getLong(AlarmSoundService.SNOOZE_UNTIL, 0L)
            val exact = Permissions.canSchedule(context)
            if (exact && regular != null && regular - now in 1..PRE_ALARM_LEAD_MILLIS && COUNTDOWN_NOTIFICATION_ID !in active) {
                showCountdownNotification(context, regular)
            }
            if (snooze > now && SNOOZE_NOTIFICATION_ID !in active) showSnoozeNotification(context, snooze, exact)
        }

        fun showSnoozeNotification(context: Context, at: Long, exact: Boolean) {
            if (exact) {
                showCountdownNotification(context, at, "😴 贪睡中", "稍后再次响铃，点“结束贪睡”可提前结束", snooze = true)
            } else {
                showCountdownNotification(
                    context, at, "贪睡需要精确闹钟权限", "请在贪睡结束前开启权限，才能再次响铃",
                    snooze = true, blocked = true,
                )
            }
        }

        // 倒计时通知（动态倒计时 + 「关闭闹钟」按钮）。响铃前 10 分钟用它预告；贪睡时也复用它显示
        // 「N 分钟后再响」并支持提前关。Android 16 (API 36) 上请求提级为 Live Update（状态栏胶囊/锁屏/息屏常驻）。
        fun showCountdownNotification(
            context: Context,
            triggerAt: Long,
            title: String = "🐦 鸟瘾闹钟即将响起",
            text: String = "鸟鸣闹钟即将在设定时间响起",
            snooze: Boolean = false,
            blocked: Boolean = false,
        ) {
            if (triggerAt <= 0L) return
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                COUNTDOWN_CHANNEL_ID,
                "鸟瘾闹钟倒计时",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "响铃前的倒计时提醒"
                // 倒计时和贪睡只显示剩余时间，避免在预定响铃前播放系统提示音。
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(channel)
            if (!notificationManager.countdownEnabled()) {
                countdownBlocked = true
                return
            }

            val contentIntent = PendingIntent.getActivity(
                context,
                COUNTDOWN_CONTENT_REQUEST_CODE,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // 同一时刻可能重新安排了另一组闹钟，旧通知只能操作显示时的来源。
            val cancelUri = android.net.Uri.parse("birdalarm://cancel/$snooze/$triggerAt").buildUpon()
            if (!snooze) AlarmControl.groupAt(context, triggerAt).sorted().forEach { cancelUri.appendQueryParameter("alarm", it) }
            val cancelIntent = PendingIntent.getBroadcast(
                context,
                CANCEL_REQUEST_CODE,
                Intent(context, AlarmReceiver::class.java)
                    .setAction(ACTION_CANCEL_UPCOMING)
                    .setData(cancelUri.build())
                    .putExtra(EXTRA_SNOOZE, snooze)
                    .putExtra(EXTRA_TRIGGER_AT, triggerAt),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = Notification.Builder(context, COUNTDOWN_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(Notification.CATEGORY_ALARM)
                .setOngoing(true)
                .setAutoCancel(false)
                // 后台复查会重排闹钟、重发这条通知，不能每次都出声
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setWhen(triggerAt)
                .setShowWhen(!blocked)
                .setContentIntent(contentIntent)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, if (snooze) "结束贪睡" else "跳过本次", cancelIntent)
            if (blocked) {
                builder.setTimeoutAfter((triggerAt - System.currentTimeMillis()).coerceAtLeast(1L))
            } else {
                builder.setUsesChronometer(true).setChronometerCountDown(true)
                requestPromotedOngoing(builder)
            }
            notificationManager.notify(if (snooze) SNOOZE_NOTIFICATION_ID else COUNTDOWN_NOTIFICATION_ID, builder.build())
        }

        // 只跳过通知对应的正式闹钟，保留正在响铃和等待贪睡的时刻。
        private fun cancelUpcoming(context: Context, skipTriggerAt: Long, ids: Set<String>) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            listOf(1001, 1004).forEach { alarmManager.cancel(alarmBroadcastPendingIntent(context, it)) }
            alarmManager.cancel(preAlarmPendingIntent(context, 0L))
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.cancel(COUNTDOWN_NOTIFICATION_ID)
            notificationManager.cancel(MainActivity.GUARD_NOTIFICATION_ID)
            AlarmControl.skip(context, skipTriggerAt, ids)
            armNextUpcoming(context, skipTriggerAt)
            if (context.getSystemService(android.os.UserManager::class.java).isUserUnlocked && Store.needsLightSync(context)) {
                Store.invalidateLight()
                LightSync.schedule(context, java.time.Duration.ofSeconds(1))
            }
        }

        // 在 Android 16 (API 36) 上把常驻通知请求提级为 Live Update。
        // 用 extra 字符串 + addExtras，避免依赖 compileSdk 36 才有的符号，低版本上自动忽略。
        fun requestPromotedOngoing(builder: Notification.Builder) {
            if (Build.VERSION.SDK_INT >= 36) {
                builder.addExtras(
                    Bundle().apply { putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true) }
                )
            }
        }
    }
}
