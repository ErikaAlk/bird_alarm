package com.birdalarm.bird_alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.time.Duration
import kotlinx.coroutines.launch

/** 先用设备存储的时刻续排，解锁后再读取课表和节假日，补足后续时刻。 */
internal fun BroadcastReceiver.refreshQueue(context: Context, clockChanged: Boolean = false) {
    if (!context.getSystemService(android.os.UserManager::class.java).isUserUnlocked) return
    val app = context.applicationContext as BirdApplication
    val pending = goAsync()
    Store.scope.launch {
        try {
            app.initializeBackup()
            Store.init(app, syncOnStart = false)
            Store.refreshRegularQueue(clockChanged)
        } finally {
            pending.finish()
        }
    }
}

/**
 * 重启和覆盖安装后补排闹钟。AlarmManager 的闹钟重启就全没了，覆盖安装后也不保证还在；
 * 以前要等打开 App（Store.sync）才会重排，这期间闹钟不响。
 *
 * 首次解锁前只读设备存储中的 upcoming_triggers，解锁后按当前时间重新计算。
 *
 * 收 LOCKED_BOOT_COMPLETED：引擎 prefs 在设备加密存储里（[nativePrefs]），开机后还没解锁就能补排。
 * 解锁后还会再来一次 BOOT_COMPLETED，重排一遍无害。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        val clockChanged = intent.action == Intent.ACTION_TIMEZONE_CHANGED || intent.action == Intent.ACTION_TIME_CHANGED
        val hasQueue = nativePrefs(context).contains("upcoming_triggers")
        val unlocked = context.getSystemService(android.os.UserManager::class.java).isUserUnlocked
        if (clockChanged && !hasQueue) return
        if (unlocked) {
            (context.applicationContext as BirdApplication).initializeBackup()
            if (Store.needsLightSync(context)) LightSync.schedule(context, Duration.ofMinutes(1))
        }
        // 进程没了，铃也就停了。留着 ringing_asset 的话打开 App 会弹出没有声音的响铃页，界面层也不肯重排。
        // 本进程正在响就别动：解锁前响起来、响着的时候解锁，这时才收到 BOOT_COMPLETED
        if (!clockChanged && !NativeAlarmPlayer.isPlaying()) AlarmControl.stopSound(context)
        val now = System.currentTimeMillis()
        if (hasQueue) AlarmControl.adjustTimeZone(context)
        val first = readUpcomingTriggers(context).firstOrNull()
        if (first != null && awaitingDelivery(first, now)) {
            armAlarmAt(context, first)
        } else if (hasQueue) {
            armNextUpcoming(context, now)
        }
        val snoozeUntil = nativePrefs(context)
            .getLong(AlarmSoundService.SNOOZE_UNTIL, 0L)
        if (snoozeUntil > now || awaitingDelivery(snoozeUntil, now)) armSnooze(context, snoozeUntil)
        if (hasQueue && unlocked) refreshQueue(context, clockChanged)
    }

    private companion object {
        val ACTIONS = setOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED,
            android.app.AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        )
    }
}
