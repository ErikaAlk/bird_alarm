package com.birdalarm.bird_alarm

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue

/** 响铃期间的前台服务，也负责测试闹钟的倒计时。每条命令处理完后，由返回值决定服务是否继续运行。 */
class AlarmSoundService : Service() {
    private class Countdown(val ring: Runnable, val wakeLock: PowerManager.WakeLock?)

    private val clock = Handler(Looper.getMainLooper())
    private val notices = RingNotification(this)
    private var countdown: Countdown? = null
    private var playingTrigger = 0L

    private val ringing get() = AlarmControl.ringingAsset(this) != null
    private val busy get() = countdown != null || ringing

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val interrupted = intent == null || action == ACTION_CANCEL_TEST && countdown == null
        val keepRunning = interrupted && recover(intent) || when (action) {
            ACTION_ARM -> {
                if (!busy) arm(intent.getLongExtra(EXTRA_TRIGGER_AT_MILLIS, 0L))
                true
            }
            ACTION_CANCEL_TEST -> cancelTest(intent)
            ACTION_RING, ACTION_STOP, ACTION_SNOOZE -> if (belongsToRound(intent)) handleRound(action) else busy
            else -> {
                startForeground(NOTIFICATION_ID, notices.idle())
                false
            }
        }
        if (keepRunning) return START_STICKY
        stopSelf(startId)
        return START_NOT_STICKY
    }

    /** 系统重建服务后继续中断的响铃或测试倒计时。贪睡已登记时只等待下次广播。 */
    private fun recover(intent: Intent?): Boolean {
        if (NativeAlarmPlayer.restoreInterrupted(this)) return ring(keepTrigger = true)
        if (busy) return true
        val deadline = nativePrefs(this).getLong(TEST_DEADLINE, 0L)
        val cancelled = intent?.data == testUri(deadline)
        if (!cancelled && canResumeTest(deadline, SystemClock.elapsedRealtime(), AlarmControl.snoozePending(this))) {
            arm(deadline)
            return true
        }
        clearTest()
        return false
    }

    /** 通知可能晚于下一轮响铃才被点击，只接受当前这一轮的操作。 */
    private fun belongsToRound(intent: Intent): Boolean =
        intent.data == ringActionUri(this) && (ringing || NativeAlarmPlayer.restoreInterrupted(this))

    private fun handleRound(action: String): Boolean = when (action) {
        ACTION_RING -> ring(keepTrigger = true, wakeRequested = true)
        ACTION_SNOOZE -> snooze()
        else -> {
            NativeAlarmPlayer.stop(this)
            false
        }
    }

    override fun onDestroy() {
        clearTest()
        // 停止后的旧服务可能晚于下一次闹钟广播才销毁，不能清除新一轮待播放的鸟鸣。
        val current = nativePrefs(this).getLong(AlarmControl.LAST_TRIGGER, 0L)
        if (matchesRingingRound(playingTrigger, current, AlarmControl.ringingAsset(this))) NativeAlarmPlayer.stop(this)
        super.onDestroy()
    }

    // ───── 测试倒计时 ─────

    private fun arm(deadline: Long) {
        fun remaining() = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        testAt = deadline
        nativePrefs(this).edit().putLong(TEST_DEADLINE, deadline).apply()
        val wait = remaining()
        startForeground(NOTIFICATION_ID, notices.testing(System.currentTimeMillis() + wait, cancelTestIntent(this, deadline)))
        // Handler 的计时在深度睡眠时暂停。只在测试倒计时期间保持处理器运行，屏幕仍可熄灭。
        val wakeLock = if (wait == 0L) null else getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bird_alarm:test_countdown").apply {
                setReferenceCounted(false)
                acquire(wait.coerceAtMost(TEST_DURATION) + 1_000L)
            }
        val finish = Runnable {
            if (ringing) clearTest() else if (!ring()) stopSelf()
        }
        countdown = Countdown(finish, wakeLock)
        clock.postDelayed(finish, remaining())
    }

    private fun cancelTest(intent: Intent): Boolean {
        if (countdown != null && intent.data == testUri(testAt)) {
            clearTest()
            if (!ringing) stopForeground(STOP_FOREGROUND_REMOVE)
        }
        return busy
    }

    private fun clearTest() {
        countdown?.let {
            clock.removeCallbacks(it.ring)
            if (it.wakeLock?.isHeld == true) it.wakeLock.release()
        }
        countdown = null
        testAt = 0L
        nativePrefs(this).edit().remove(TEST_DEADLINE).apply()
    }

    // ───── 响铃与贪睡 ─────

    /** 返回是否已经开始播放。[wakeRequested] 表示接收器已经点亮屏幕并打开响铃页。 */
    private fun ring(keepTrigger: Boolean = false, wakeRequested: Boolean = false): Boolean {
        val prefs = nativePrefs(this)
        var fullScreen = false
        if (!wakeRequested) {
            prefs.edit().putBoolean("launch_alarm", true).apply {
                if (!keepTrigger) remove(AlarmControl.ACTIVE_ID).putLong(AlarmControl.LAST_TRIGGER, System.currentTimeMillis())
            }.apply()
            fullScreen = prepareAlarmWake(this, "bird_alarm:service_wake", postingNotification = true)
        }
        clearTest()
        // 通知里要写鸟名，先选定本轮鸟鸣再发通知。
        NativeAlarmPlayer.ensureRingingAsset(this)
        playingTrigger = prefs.getLong(AlarmControl.LAST_TRIGGER, 0L)
        startForeground(NOTIFICATION_ID, notices.ringing())
        NativeAlarmPlayer.start(this)
        if (!NativeAlarmPlayer.isPlaying()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            return false
        }
        // 手机正在使用时只显示通知。
        if (fullScreen) showRingPage(this)
        return true
    }

    /** 返回响铃是否仍在继续。没有精确闹钟权限时无法安排下次响铃，所以不停止当前这一轮。 */
    private fun snooze(): Boolean {
        if (!Permissions.canSchedule(this)) {
            // 系统重建服务时，通知操作可能先于恢复播放的空 Intent 到达。
            val continues = NativeAlarmPlayer.isPlayingOrRecovering() || ring(keepTrigger = true)
            Toast.makeText(this, "请先允许精确闹钟，当前响铃将继续", Toast.LENGTH_LONG).show()
            return continues
        }
        val until = System.currentTimeMillis() + SNOOZE_MINUTES * 60_000L
        // 先记下贪睡到几点，再停铃：stop() 清 ringing_asset 时界面的监听会在主线程上同步回调，
        // 它据此判断这一轮是贪睡、不重排（没有启用的闹钟时重排会把贪睡一起撤掉）
        nativePrefs(this).edit().putLong(SNOOZE_UNTIL, until).apply()
        armSnooze(this, until)
        NativeAlarmPlayer.stop(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        return false
    }

    companion object {
        /** 测试闹钟响铃时的开机计时，0 表示没有测试。 */
        var testAt by mutableLongStateOf(0L)
            private set

        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "bird_alarm_ringing"
        const val SNOOZE_REQUEST_CODE = 1005
        const val SNOOZE_MINUTES = 5
        const val SNOOZE_UNTIL = "snooze_until"
        const val EXTRA_TRIGGER_AT_MILLIS = "trigger_at_millis"
        private const val TEST_DEADLINE = "test_deadline_elapsed"

        // 覆盖安装后，系统仍可能送来旧版本登记的操作，名称保持不变。
        const val ACTION_ARM = "com.birdalarm.bird_alarm.ARM_ALARM_SOUND"
        const val ACTION_RING = "com.birdalarm.bird_alarm.RING_ALARM_SOUND"
        const val ACTION_SNOOZE = "com.birdalarm.bird_alarm.SNOOZE_ALARM_SOUND"
        const val ACTION_STOP = "com.birdalarm.bird_alarm.STOP_ALARM_SOUND"
        private const val ACTION_CANCEL_TEST = "com.birdalarm.bird_alarm.CANCEL_TEST"

        private fun testUri(at: Long) = Uri.parse("birdalarm://test/$at")

        fun cancelTestIntent(context: Context, at: Long): Intent =
            Intent(context, AlarmSoundService::class.java).setAction(ACTION_CANCEL_TEST).setData(testUri(at))

        /** 只对当前这一轮响铃有效的命令。 */
        internal fun roundIntent(context: Context, action: String): Intent =
            Intent(context, AlarmSoundService::class.java).setAction(action).setData(ringActionUri(context))

        /** 返回系统是否接受了启动请求。被拒绝时由调用方直接播放。 */
        internal fun requestRinging(context: Context): Boolean =
            runCatching { context.startForegroundService(roundIntent(context, ACTION_RING)) }.getOrNull() != null
    }
}
