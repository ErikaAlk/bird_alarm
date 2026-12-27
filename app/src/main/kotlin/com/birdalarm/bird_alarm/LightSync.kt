package com.birdalarm.bird_alarm

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.Duration

/**
 * 光闹钟的后台复查：HA 在线就推给 HA，离线就用蓝牙写进灯里。同一时间只有一个闹钟在等，每次推送结束时由 [Store] 排下一个。
 * 用 AlarmManager 定时：ColorOS 会冻结退到后台的应用，WorkManager 的任务要等再打开应用才放行，只有闹钟能准时唤醒。
 */
object LightSync {
    private const val REQUEST_CODE = 1015

    fun schedule(context: Context, delay: Duration) {
        if (!Permissions.canSchedule(context)) return
        val prefs = nativePrefs(context)
        val now = System.currentTimeMillis()
        val pending = prefs.getLong("light_recheck_at", 0L)
        val at = minOf(now + delay.toMillis(), pending.takeIf { it > now } ?: Long.MAX_VALUE)
        context.getSystemService(AlarmManager::class.java)
            .setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(context))
        prefs.edit().putLong("light_recheck_at", at).apply()
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(pendingIntent(context))
        nativePrefs(context).edit().remove("light_recheck_at").apply()
    }

    private fun pendingIntent(context: Context) = PendingIntent.getBroadcast(
        context, REQUEST_CODE, Intent(context, LightSyncReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

class LightSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Store.needsLightSync(context)) return
        // 先排好下一次：这一轮中途进程被杀，也不会从此不再复查
        LightSync.schedule(context, Store.nextLightCheck(context))
        context.startForegroundService(Intent(context, LightSyncService::class.java))
    }
}

/**
 * 跑一次复查，跑完就停。必须是前台服务：闹钟唤醒约 3 秒后 ColorOS 会再次冻结应用，蓝牙扫描加连接来不及做完。
 * 系统对 10 秒内结束的前台服务不显示通知，所以平时看不到它。
 */
class LightSyncService : Service() {
    private val scope = MainScope()
    private lateinit var wakeLock: PowerManager.WakeLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "光闹钟同步", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bird_alarm:light_sync")
        wakeLock.setReferenceCounted(false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            NOTIFICATION_ID,
            Notification.Builder(this, CHANNEL_ID).setContentTitle("正在同步光闹钟").setSmallIcon(android.R.drawable.ic_lock_idle_alarm).build(),
        )
        wakeLock.acquire(WAKE_LIMIT_MS)
        scope.launch {
            (application as BirdApplication).initializeBackup()
            Store.init(applicationContext, syncOnStart = false)
            Store.recheckLight()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL_ID = "bird_alarm_light_sync"
        const val NOTIFICATION_ID = 1016
        const val WAKE_LIMIT_MS = 240_000L
    }
}
