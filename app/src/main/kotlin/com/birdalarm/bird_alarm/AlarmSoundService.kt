package com.birdalarm.bird_alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue

class AlarmSoundService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var armedRunnable: Runnable? = null
    private var testWakeLock: PowerManager.WakeLock? = null
    private var playingTrigger = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 系统重建仍在响铃的服务时，沿用本轮鸟鸣和通知操作标识。贪睡已登记时只等待下次广播。
        if (intent == null || intent.action == ACTION_CANCEL_TEST && armedRunnable == null) {
            if (NativeAlarmPlayer.restoreInterrupted(this)) {
                ring(keepTrigger = true)
                return START_STICKY
            }
            if (armedRunnable != null || AlarmControl.ringingAsset(this) != null) return START_STICKY
            val saved = nativePrefs(this).getLong(TEST_DEADLINE, 0L)
            if (intent?.data != testUri(saved) && canResumeTest(saved, SystemClock.elapsedRealtime(), AlarmControl.snoozePending(this))) {
                arm(saved)
                return START_STICKY
            }
            clearTest()
        }
        if (intent?.action == ACTION_STOP || intent?.action == ACTION_SNOOZE || intent?.action == ACTION_RING) {
            val current = intent.data == ringActionUri(this)
            if (!current || (AlarmControl.ringingAsset(this) == null && !NativeAlarmPlayer.restoreInterrupted(this))) {
                if (armedRunnable != null || AlarmControl.ringingAsset(this) != null) return START_STICKY
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        when (intent?.action) {
            ACTION_CANCEL_TEST -> {
                if (armedRunnable != null && intent.data == testUri(testAt)) {
                    clearTest()
                    if (AlarmControl.ringingAsset(this) == null) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(startId)
                        return START_NOT_STICKY
                    }
                }
                if (armedRunnable != null || AlarmControl.ringingAsset(this) != null) return START_STICKY
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                NativeAlarmPlayer.stop(this)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ARM -> {
                if (armedRunnable != null || AlarmControl.ringingAsset(this) != null) return START_STICKY
                val triggerAtMillis = intent.getLongExtra(EXTRA_TRIGGER_AT_MILLIS, 0L)
                arm(triggerAtMillis)
                return START_STICKY
            }
            ACTION_RING -> {
                ring(keepTrigger = true, wakeRequested = true)
                return START_STICKY
            }
            ACTION_SNOOZE -> {
                snooze()
                return if (NativeAlarmPlayer.isPlayingOrRecovering()) START_STICKY else START_NOT_STICKY
            }
        }
        // 没有正在响铃的记录，满足前台契约后立即停止。
        startForeground(NOTIFICATION_ID, buildNotification(isRinging = false))
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        clearTest()
        // stopSelf 后旧服务的销毁可能晚于下一次闹钟广播，不能清除新一轮待播放的鸟鸣。
        val current = nativePrefs(this).getLong(AlarmControl.LAST_TRIGGER, 0L)
        if (matchesRingingRound(playingTrigger, current, AlarmControl.ringingAsset(this))) {
            NativeAlarmPlayer.stop(this)
        }
        super.onDestroy()
    }

    private fun clearTest() {
        armedRunnable?.let { handler.removeCallbacks(it) }
        armedRunnable = null
        testWakeLock?.let { if (it.isHeld) it.release() }
        testWakeLock = null
        testAt = 0L
        nativePrefs(this).edit().remove(TEST_DEADLINE).apply()
    }

    private fun arm(triggerAtMillis: Long) {
        testAt = triggerAtMillis
        nativePrefs(this).edit().putLong(TEST_DEADLINE, triggerAtMillis).apply()
        val delay = (triggerAtMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        startForeground(NOTIFICATION_ID, buildNotification(isRinging = false, triggerAtMillis = System.currentTimeMillis() + delay))
        // Handler 的计时在深度睡眠时暂停。只在测试倒计时期间保持处理器运行，屏幕仍可熄灭。
        if (delay > 0L) {
            testWakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bird_alarm:test_countdown").apply {
                    setReferenceCounted(false)
                    acquire(delay.coerceAtMost(TEST_DURATION) + 1_000L)
                }
        }
        armedRunnable = Runnable {
            if (AlarmControl.ringingAsset(this) == null) ring() else clearTest()
        }
        handler.postDelayed(armedRunnable!!, (triggerAtMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
    }

    private fun ring(keepTrigger: Boolean = false, wakeRequested: Boolean = false) {
        val prefs = nativePrefs(this)
        val fullScreen = if (!wakeRequested) {
            val editor = prefs.edit().putBoolean("launch_alarm", true)
            if (!keepTrigger) editor.remove(AlarmControl.ACTIVE_ID).putLong(AlarmControl.LAST_TRIGGER, System.currentTimeMillis())
            editor.apply()
            prepareAlarmWake(this, "bird_alarm:service_wake", postingNotification = true)
        } else false
        clearTest()
        // 先确定本轮鸟鸣，确保通知能显示正确鸟名（通知在播放器启动前就要构建）。
        NativeAlarmPlayer.ensureRingingAsset(this)
        playingTrigger = prefs.getLong(AlarmControl.LAST_TRIGGER, 0L)
        startForeground(NOTIFICATION_ID, buildNotification(isRinging = true))
        NativeAlarmPlayer.start(this)
        if (!NativeAlarmPlayer.isPlaying()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        // 锁屏/息屏时把主界面(MainActivity, 含 showWhenLocked)带到前台显示全屏
        // 响铃遮罩；亮屏已解锁时不打断用户，只用通知。通知的全屏意图作为兜底。
        if (fullScreen) {
            try {
                startActivity(fullScreenAlarmIntent(this))
            } catch (_: Exception) {
            }
        }
    }

    // 贪睡：停掉当前铃声与通知，N 分钟后重新触发响铃。
    private fun snooze() {
        if (!Permissions.canSchedule(this)) {
            // 系统重建服务时，通知操作可能先于恢复播放的空 Intent 到达。
            if (!NativeAlarmPlayer.isPlayingOrRecovering()) ring(keepTrigger = true)
            android.widget.Toast.makeText(this, "请先允许精确闹钟，当前响铃将继续", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val triggerAt = System.currentTimeMillis() + SNOOZE_MINUTES * 60_000L
        // 先记下贪睡到几点，再停铃：stop() 清 ringing_asset 时界面的监听会在主线程上同步回调，
        // 它据此判断这一轮是贪睡、不重排（没有启用的闹钟时重排会把贪睡一起撤掉）
        nativePrefs(this).edit().putLong(SNOOZE_UNTIL, triggerAt).apply()
        armSnooze(this, triggerAt)
        NativeAlarmPlayer.stop(this)
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(NOTIFICATION_ID)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun currentBirdName(): String {
        val prefs = nativePrefs(this)
        return BirdAlarmAssets.cnNameFor(this, prefs.getString("ringing_asset", null))
    }

    private fun buildNotification(
        isRinging: Boolean,
        triggerAtMillis: Long = 0L,
    ): Notification {
        val channelId = CHANNEL_ID
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            channelId,
            "鸟瘾闹钟响铃",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "闹钟响铃"
            // 鸟鸣由播放器负责。系统通知音会占用音频焦点并压低开头的鸟鸣。
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(channel)

        // 始终指向 MainActivity：响铃时带 launch_alarm，由应用内响铃页接管。
        val activityIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            if (isRinging) putExtra("launch_alarm", true)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            1002,
            activityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1003,
            Intent(this, AlarmSoundService::class.java).setAction(ACTION_STOP).setData(ringActionUri(this)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val snoozeIntent = PendingIntent.getService(
            this,
            1006,
            Intent(this, AlarmSoundService::class.java).setAction(ACTION_SNOOZE).setData(ringActionUri(this)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val contentText =
            if (isRinging && nativePrefs(this).getBoolean(QUIZ, false)) {
                "可以直接关闭闹钟或贪睡"
            } else if (isRinging) {
                "正在叫的是“${currentBirdName()}”"
            } else if (triggerAtMillis > 0) {
                "倒计时结束后响铃"
            } else {
                "下一次鸟鸣闹钟已守护"
            }
        val title = when {
            isRinging -> "🐦 鸟瘾闹钟正在响起"
            triggerAtMillis > 0 -> "测试闹钟"
            else -> "鸟瘾闹钟已启用"
        }
        return Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(contentText)
            .setTicker(title)
            .setCategory(if (isRinging) Notification.CATEGORY_ALARM else Notification.CATEGORY_STATUS)
            .setPriority(if (isRinging) Notification.PRIORITY_MAX else Notification.PRIORITY_LOW)
            .setOngoing(true)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setWhen(if (triggerAtMillis > 0) triggerAtMillis else System.currentTimeMillis())
            .setShowWhen(true)
            .apply {
                if (isRinging) setFullScreenIntent(contentIntent, true)
                if (!isRinging && triggerAtMillis > 0) {
                    setUsesChronometer(true)
                    setChronometerCountDown(true)
                    val cancel = PendingIntent.getService(
                        this@AlarmSoundService, 1019, cancelTestIntent(this@AlarmSoundService, testAt),
                        PendingIntent.FLAG_IMMUTABLE,
                    )
                    addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消测试", cancel)
                }
            }
            .setContentIntent(contentIntent)
            .apply {
                // 只有"正在响铃"时才给 关闭 / 贪睡 按钮，并提级为 Live Update（流体云胶囊）。
                // 全屏响铃由 MainActivity(showWhenLocked) + 应用内响铃页负责，与这里的
                // 提级互不影响，所以 Live Update 与全屏可同时成立。
                if (isRinging) {
                    addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭", stopIntent)
                    addAction(
                        android.R.drawable.ic_lock_idle_alarm,
                        "贪睡 $SNOOZE_MINUTES 分钟",
                        snoozeIntent
                    )
                    AlarmReceiver.requestPromotedOngoing(this)
                }
            }
            .build()
    }

    companion object {
        var testAt by mutableLongStateOf(0L)
            private set
        private const val ACTION_CANCEL_TEST = "com.birdalarm.bird_alarm.CANCEL_TEST"
        private const val TEST_DEADLINE = "test_deadline_elapsed"
        private fun testUri(at: Long) = android.net.Uri.parse("birdalarm://test/$at")
        fun cancelTestIntent(context: android.content.Context, at: Long) =
            Intent(context, AlarmSoundService::class.java).setAction(ACTION_CANCEL_TEST).setData(testUri(at))

        const val ACTION_ARM = "com.birdalarm.bird_alarm.ARM_ALARM_SOUND"
        const val ACTION_RING = "com.birdalarm.bird_alarm.RING_ALARM_SOUND"
        const val ACTION_STOP = "com.birdalarm.bird_alarm.STOP_ALARM_SOUND"
        const val ACTION_SNOOZE = "com.birdalarm.bird_alarm.SNOOZE_ALARM_SOUND"
        const val EXTRA_TRIGGER_AT_MILLIS = "trigger_at_millis"
        const val CHANNEL_ID = "bird_alarm_ringing"
        const val NOTIFICATION_ID = 1001
        const val SNOOZE_MINUTES = 5
        const val SNOOZE_REQUEST_CODE = 1005
        const val SNOOZE_UNTIL = "snooze_until"
    }
}
