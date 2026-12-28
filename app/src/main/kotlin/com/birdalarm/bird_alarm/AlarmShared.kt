package com.birdalarm.bird_alarm

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.PowerManager
import android.os.UserManager
import java.time.ZoneId

// 原生侧各组件（接收器 / 服务 / 播放器 / 主活动）共用的状态存储文件名。集中成常量，避免某处手抄
// 出错时静默读到一个空的 prefs，导致 ringing_asset / launch_alarm 等协调标志失灵、闹钟行为出错。
const val PREFS_NAME = "bird_alarm_native"
private const val KEY_IN_DEVICE_STORAGE = "moved_to_device_storage"

/**
 * 引擎 prefs 的唯一入口，谁都别再直接 getSharedPreferences(PREFS_NAME)。
 * 放在设备加密存储里：手机夜里重启、早上还没解锁时，开机补排（LOCKED_BOOT_COMPLETED）和闹钟广播也读得到。
 * 2.0.2 及以前（含 Flutter 版）在凭据加密存储，解锁后第一次用到时整份搬过来，只搬一次。
 * 搬之前解锁前写进来的（开机补排清 ringing_asset 之类）会被旧数据盖掉，本来也没用。
 */
@Synchronized
fun nativePrefs(context: Context): SharedPreferences {
    val app = context.applicationContext
    val storage = app.createDeviceProtectedStorageContext()
    val prefs = storage.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    if (prefs.getBoolean(KEY_IN_DEVICE_STORAGE, false) || !app.getSystemService(UserManager::class.java).isUserUnlocked) return prefs
    // 先等解锁前排队的 apply() 落盘，免得它晚到、把搬过来的文件盖掉。搬失败就不记标记，下次再搬
    prefs.edit().commit()
    if (!storage.moveSharedPreferencesFrom(app, PREFS_NAME)) return prefs
    // 搬完会作废两边的缓存，要重新取一次
    return storage.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also {
        it.edit().putBoolean(KEY_IN_DEVICE_STORAGE, true).commit()
    }
}

// Android 16 (API 36) 把常驻通知请求提级为 Live Update 用的 extra key。
// 用字符串字面量而非 compileSdk 36 才有的符号，低版本上自动忽略。
const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

// 唤醒前记录是否需要全屏。没有锁屏时，抢先亮屏会让系统把全屏通知当作已解锁时的普通提醒。
@Suppress("DEPRECATION")
internal fun prepareAlarmWake(context: Context, tag: String, postingNotification: Boolean): Boolean {
    val power = context.getSystemService(PowerManager::class.java)
    val locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    val asleep = !power.isInteractive
    val notifications = context.getSystemService(NotificationManager::class.java)
    val wakeWithActivity = postingNotification && asleep && !locked &&
        context.getSystemService(UserManager::class.java).isUserUnlocked &&
        notifications.areNotificationsEnabled() &&
        (android.os.Build.VERSION.SDK_INT < 34 || notifications.canUseFullScreenIntent()) &&
        (notifications.getNotificationChannel(AlarmSoundService.CHANNEL_ID)?.importance
            ?: NotificationManager.IMPORTANCE_HIGH) >= NotificationManager.IMPORTANCE_HIGH &&
        // 测试倒计时、连续到点都可能已发布同一 ID。更新通知不会再次触发系统全屏唤醒。
        notifications.activeNotifications.none { it.id == AlarmSoundService.NOTIFICATION_ID }
    val flags = if (wakeWithActivity) PowerManager.PARTIAL_WAKE_LOCK
        else PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP
    power.newWakeLock(flags, tag).acquire(30_000)
    return locked || asleep
}

// 响铃时把主界面(MainActivity, 含 showWhenLocked)带到前台、由应用内响铃页接管的 Intent。
// 这四个 flag 与 launch_alarm 是绕过 Android 14+ BAL 的关键，集中一处，避免某路径漏 flag 导致全屏弹不出来。
fun fullScreenAlarmIntent(context: Context): Intent {
    return Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        putExtra("launch_alarm", true)
    }
}

// 排 / 取消「闹钟广播」用的 PendingIntent（请求码区分多路：1001/1004 主闹钟、1005 贪睡）。
// 取消时只查找原来的广播，避免改写已经排队的时刻。
fun alarmBroadcastPendingIntent(context: Context, requestCode: Int, at: Long = 0L): PendingIntent {
    return PendingIntent.getBroadcast(
        context,
        requestCode,
        Intent(context, AlarmReceiver::class.java)
            .putExtra(AlarmReceiver.EXTRA_TRIGGER_AT, at)
            .putExtra(AlarmReceiver.EXTRA_SNOOZE, requestCode == AlarmSoundService.SNOOZE_REQUEST_CODE),
        PendingIntent.FLAG_IMMUTABLE or (if (at > 0) PendingIntent.FLAG_UPDATE_CURRENT else 0)
    )
}

// 在 triggerAt 排贪睡(1005)，并显示带有“结束贪睡”操作的独立通知。
// snooze_until 由调用方先写好。响铃时点贪睡（AlarmSoundService.snooze）和开机补排（BootReceiver）共用。
fun armSnooze(context: Context, triggerAt: Long, checkExisting: Boolean = false) {
    if (!Permissions.canSchedule(context)) {
        AlarmReceiver.showSnoozeNotification(context, triggerAt, exact = false)
        return
    }
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    val show = alarmShowIntent(context, 1018)
    val registered = if (checkExisting) alarmManager.nextAlarmClock else null
    if (registered == null || !keepRegisteredAlarm(
            triggerAt, System.currentTimeMillis(), registered.triggerTime, registered.showIntent == show,
        )) {
        val pendingIntent = alarmBroadcastPendingIntent(context, AlarmSoundService.SNOOZE_REQUEST_CODE, triggerAt)
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, show), pendingIntent)
    }
    AlarmReceiver.showSnoozeNotification(context, triggerAt, exact = true)
}

// 撤掉贪睡(1005)一律走这里：闹钟和 snooze_until 要一起清，只撤闹钟不清记录的话，
// 界面会以为还有贪睡在等、响铃结束时跳过重排（AlarmControl.snoozePending）。
fun cancelSnooze(context: Context) {
    (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        .cancel(alarmBroadcastPendingIntent(context, AlarmSoundService.SNOOZE_REQUEST_CODE))
    nativePrefs(context).edit().remove(AlarmSoundService.SNOOZE_UNTIL).apply()
    context.getSystemService(NotificationManager::class.java).cancel(AlarmReceiver.SNOOZE_NOTIFICATION_ID)
}

fun restoreSnooze(context: Context, now: Long) {
    val until = nativePrefs(context).getLong(AlarmSoundService.SNOOZE_UNTIL, 0L)
    if (until == 0L) return
    if (until > now || awaitingDelivery(until, now)) armSnooze(context, until, checkExisting = true)
    else cancelSnooze(context)
}

// setAlarmClock 的 show-intent：点系统状态栏「下一个闹钟」芯片时打开本应用（仅查看入口，不带 launch_alarm）。
private fun alarmShowIntent(context: Context, requestCode: Int = 1001): PendingIntent {
    val intent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP
    }
    return PendingIntent.getActivity(
        context, requestCode, intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}

fun preAlarmPendingIntent(context: Context, triggerAtMillis: Long): PendingIntent {
    return PendingIntent.getBroadcast(
        context,
        AlarmReceiver.PRE_ALARM_REQUEST_CODE,
        Intent(context, AlarmReceiver::class.java)
            .setAction(AlarmReceiver.ACTION_PRE_ALARM)
            .putExtra(AlarmReceiver.EXTRA_TRIGGER_AT, triggerAtMillis),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}

// 响铃前 10 分钟安排倒计时通知（Live Update）；若已不足 10 分钟则立即显示。
fun schedulePreAlarmCountdown(context: Context, triggerAtMillis: Long) {
    val leadAt = triggerAtMillis - AlarmReceiver.PRE_ALARM_LEAD_MILLIS
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    if (leadAt <= System.currentTimeMillis()) {
        alarmManager.cancel(preAlarmPendingIntent(context, 0L))
        AlarmReceiver.showCountdownNotification(context, triggerAtMillis)
        return
    }
    context.getSystemService(NotificationManager::class.java).cancel(AlarmReceiver.COUNTDOWN_NOTIFICATION_ID)
    alarmManager.setExactAndAllowWhileIdle(
        AlarmManager.RTC_WAKEUP, leadAt, preAlarmPendingIntent(context, triggerAtMillis)
    )
}

// 「已守护」常驻通知：普通低优先级通知（非前台服务），保留可见反馈但不把进程钉在前台。
fun showGuardNotification(context: Context) {
    val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val channel = NotificationChannel(
        MainActivity.GUARD_CHANNEL_ID, "鸟瘾闹钟守护", NotificationManager.IMPORTANCE_LOW
    ).apply {
        description = "已设定的下一次鸟鸣闹钟提示"
        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        setShowBadge(false)
    }
    notificationManager.createNotificationChannel(channel)
    val contentIntent = PendingIntent.getActivity(
        context, MainActivity.GUARD_CONTENT_REQUEST_CODE,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    val notification = Notification.Builder(context, MainActivity.GUARD_CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
        .setContentTitle("鸟瘾闹钟已启用")
        .setContentText("下一次鸟鸣闹钟已守护")
        .setCategory(Notification.CATEGORY_STATUS)
        .setOngoing(true)
        .setAutoCancel(false)
        .setShowWhen(false)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setContentIntent(contentIntent)
        .build()
    notificationManager.notify(MainActivity.GUARD_NOTIFICATION_ID, notification)
}

// 在 triggerAtMillis 排一个完整闹钟：精确闹钟(setAlarmClock + setExactAndAllowWhileIdle) +
// 响铃前倒计时 + 已守护通知。App 排程（Store.sync） 与 AlarmReceiver(关闭倒计时后续排下一次) 共用。
fun armAlarmAt(context: Context, triggerAtMillis: Long, checkExisting: Boolean = false) {
    if (!Permissions.canSchedule(context)) {
        clearRegularNotifications(context)
        return
    }
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    val show = alarmShowIntent(context)
    val registered = if (checkExisting) alarmManager.nextAlarmClock else null
    // 到点前重新登记会受到系统最短等待时间限制。仅保留系统仍能确认的同一条正式排程。
    if (registered == null || !keepRegisteredAlarm(
            triggerAtMillis, System.currentTimeMillis(), registered.triggerTime, registered.showIntent == show,
            nativePrefs(context).getLong(AlarmSoundService.SNOOZE_UNTIL, 0L),
        )) {
        val info = AlarmManager.AlarmClockInfo(triggerAtMillis, show)
        alarmManager.setAlarmClock(info, alarmBroadcastPendingIntent(context, 1001, triggerAtMillis))
        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP, triggerAtMillis, alarmBroadcastPendingIntent(context, 1004, triggerAtMillis)
        )
    }
    schedulePreAlarmCountdown(context, triggerAtMillis)
    if (AlarmControl.ringingAsset(context) == null) showGuardNotification(context)
}

private fun clearRegularNotifications(context: Context) {
    val notifications = context.getSystemService(NotificationManager::class.java)
    notifications.cancel(AlarmReceiver.COUNTDOWN_NOTIFICATION_ID)
    notifications.cancel(MainActivity.GUARD_NOTIFICATION_ID)
}

// App 下发的「接下来若干次」发生时刻（逗号分隔的毫秒）。原生据此在每次响铃后/关闭后推进、续排下一次，
// 这样相近的多个闹钟也能一个接一个自动排上，不依赖打开 App。App 每次同步会刷新整张表。
fun saveUpcomingTriggers(context: Context, csv: String) {
    nativePrefs(context)
        .edit().putString("upcoming_triggers", csv).apply()
}

fun readUpcomingTriggers(context: Context): List<Long> {
    val raw = nativePrefs(context)
        .getString("upcoming_triggers", null)
    if (raw.isNullOrBlank()) return emptyList()
    return raw.split(",").mapNotNull { it.trim().toLongOrNull() }.sorted()
}

/** 初始化课表前直接注册已存的闹钟，保留刚到点但还未送达的那一次。 */
fun restoreRegular(context: Context, now: Long) {
    val queue = readUpcomingTriggers(context)
    val remaining = queue.dropWhile { it <= now && !awaitingDelivery(it, now) }
    if (remaining.size != queue.size) saveUpcomingTriggers(context, remaining.joinToString(","))
    remaining.firstOrNull()?.let { armAlarmAt(context, it, checkExisting = true) }
}

// 只移除广播接收时已到点的闹钟，或通知指明要跳过的那一次。
fun armNextUpcoming(context: Context, throughMillis: Long) {
    val remaining = remainingTriggers(readUpcomingTriggers(context), throughMillis)
    saveUpcomingTriggers(context, remaining.joinToString(","))
    val soonest = remaining.firstOrNull()
    if (soonest != null) armAlarmAt(context, soonest)
}

/**
 * 界面层对原生闹钟引擎的全部操作（Flutter 版里是 MethodChannel 的那一串方法）。
 * 状态都在 [nativePrefs] 这份 prefs 里：响铃发生在原生侧，那一刻 App 可能根本没在跑。
 */
object AlarmControl {
    const val SOURCES = "upcoming_alarm_ids"
    private const val GROUPS = "upcoming_alarm_groups"
    private const val LOCAL = "upcoming_local_times"
    private const val DEFERRED = "deferred_local_times"
    const val SKIPPED_LOCAL = "skipped_local_times"
    const val SKIPPED_IDS = "skipped_alarm_ids"
    private const val ZONE = "upcoming_zone"

    /** 时区变化时保留闹钟的本地日期和时间。贪睡仍使用原来的绝对时刻。 */
    fun adjustTimeZone(context: Context) {
        val prefs = nativePrefs(context)
        val zone = java.time.ZoneId.systemDefault()
        val previous = prefs.getString(ZONE, null)?.let(java.time.ZoneId::of) ?: return
        if (previous == zone) return
        val sources = org.json.JSONObject(prefs.getString(SOURCES, "{}")!!)
        val saved = decodeTriggerIds(prefs.getString(GROUPS, "{}")!!)
        // 续排只推进时刻表，排除已经响过或跳过的来源。
        val queue = readUpcomingTriggers(context).associateWith { at ->
            saved[at] ?: setOfNotNull(sources.optStringOrNull(at.toString()))
        }
        val (upcoming, deferred) = queueAfterZoneChange(
            prefs.localTimes(LOCAL), queue, prefs.localTimes(DEFERRED), previous, zone, System.currentTimeMillis(),
        )
        val skipped = prefs.localSkips(previous)
        prefs.edit().saveQueue(upcoming.inZone(zone), upcoming, zone)
            .putString(DEFERRED, deferred.takeIf { it.isNotEmpty() }?.let(::encodeLocalGroups))
            .saveSkipped(skipped.inZone(zone), skipped)
        if (upcoming.isEmpty() && queue.isNotEmpty()) disarmRegular(context)
    }

    private fun SharedPreferences.localTimes(key: String) = decodeLocalGroups(getString(key, "{}")!!)

    private fun SharedPreferences.Editor.saveQueue(groups: Map<Long, Set<String>>, local: LocalGroups, zone: ZoneId): SharedPreferences.Editor {
        val sources = org.json.JSONObject()
        for ((at, ids) in groups) ids.firstOrNull()?.let { sources.put(at.toString(), it) }
        return putString(ZONE, zone.id).putString(SOURCES, sources.toString())
            .putString(GROUPS, encodeTriggerIds(groups)).putString(LOCAL, encodeLocalGroups(local))
            .putString("upcoming_triggers", groups.keys.sorted().joinToString(","))
    }
    const val ACTIVE_ID = "active_alarm_id"
    const val LAST_TRIGGER = "last_trigger_at"

    /**
     * 排下一次响铃。不在这里挂前台服务（那会整夜挂前台、是耗电元凶），只排精确闹钟，到点由
     * AlarmReceiver 起前台服务播音。[upcoming] 是「接下来若干次」，响铃后 / 在通知里关掉后原生据此续排。
     * 响铃期间可只更新后续时刻，不重复注册已排好的广播。
     */
    internal fun schedule(context: Context, upcoming: Map<Long, Set<String>>, arm: Boolean, local: LocalGroups) {
        val next = upcoming.keys.min()
        val sourcesChanged = !arm && groupAt(context, next) != upcoming.getValue(next)
        nativePrefs(context).edit().remove(DEFERRED).saveQueue(upcoming, local, ZoneId.systemDefault()).apply()
        if (arm) armAlarmAt(context, next, checkExisting = true)
        else if (sourcesChanged) {
            // 保留已登记的响铃广播，只更新仍在显示的这一轮通知里的跳过按钮。
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.activeNotifications.any {
                    it.id == AlarmReceiver.COUNTDOWN_NOTIFICATION_ID && it.notification.`when` == next
                }) {
                AlarmReceiver.showCountdownNotification(context, next)
            }
        }
    }

    /** 没有启用的闹钟：撤掉所有排程和相关通知，顺带停掉正在响的。 */
    fun cancel(context: Context) {
        cancelRegular(context)
        cancelSnooze(context)
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(AlarmSoundService.NOTIFICATION_ID)
        stopSound(context)
    }

    fun cancelRegular(context: Context) {
        disarmRegular(context)
        nativePrefs(context).edit().remove(SOURCES).remove(GROUPS).remove(LOCAL).remove(DEFERRED)
            .putString("upcoming_triggers", "").apply()
    }

    private fun disarmRegular(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarmManager.cancel(alarmBroadcastPendingIntent(context, 1001))
        alarmManager.cancel(alarmBroadcastPendingIntent(context, 1004))
        alarmManager.cancel(preAlarmPendingIntent(context, 0L))
        clearRegularNotifications(context)
    }

    /**
     * 关掉本轮响铃。ringing_asset 与 launch_alarm 一起清：响铃页只看 ringing_asset，
     * 清掉它页面就收起；launch_alarm 留着的话，迟到的 onNewIntent 会再把窗口标志设回来。
     */
    fun stopSound(context: Context) {
        context.stopService(Intent(context, AlarmSoundService::class.java))
        NativeAlarmPlayer.stop(context)
    }

    /** 贪睡交给前台服务：停当前铃 + N 分钟后重排。服务此时已在前台运行，startService 即可送达。 */
    fun snooze(context: Context, trigger: Long) {
        context.startService(Intent(context, AlarmSoundService::class.java).setAction(AlarmSoundService.ACTION_SNOOZE).setData(ringActionUri(trigger)))
    }

    /**
     * 设置页的「测试闹钟」：10 秒后走一遍前台服务响铃链路。它不经 AlarmManager，所以不撤正常的闹钟
     * （Flutter 版会撤，测试铃要是被贪睡掉，正常闹钟就一直空着，直到下次重排）。
     */
    fun test(context: Context) {
        if (AlarmSoundService.testAt != 0L || ringingAsset(context) != null) return
        val intent = Intent(context, AlarmSoundService::class.java)
            .setAction(AlarmSoundService.ACTION_ARM)
            .putExtra(AlarmSoundService.EXTRA_TRIGGER_AT_MILLIS, android.os.SystemClock.elapsedRealtime() + TEST_DURATION)
        context.startForegroundService(intent)
    }

    /** 本轮正在响的鸟鸣（原生引用路径）；没在响返回 null。响铃页是否显示只看它。 */
    fun ringingAsset(context: Context): String? = nativePrefs(context).getString("ringing_asset", null)

    const val SKIPPED = "skipped_triggers"

    fun skippedTriggers(context: Context): Map<Long, Set<String>> {
        val now = System.currentTimeMillis()
        return nativePrefs(context).savedSkips().filterKeys { it > now }
    }

    private fun SharedPreferences.savedSkips(): Map<Long, Set<String>> {
        val legacy = getStringSet(SKIPPED, emptySet()).orEmpty().map { it.toLong() } + getLong("skip_trigger_at", 0L)
        val saved = getString(SKIPPED_IDS, null)?.let(::decodeTriggerIds).orEmpty()
        return legacy.filter { it > 0 }.associateWith { emptySet<String>() } + saved
    }

    private fun SharedPreferences.localSkips(zone: ZoneId) =
        localTimes(SKIPPED_LOCAL).retainSources(savedSkips(), zone).retainSkips(System.currentTimeMillis())

    private fun SharedPreferences.Editor.saveSkipped(groups: Map<Long, Set<String>>, local: LocalGroups) {
        remove("skip_trigger_at").remove(SKIPPED).putString(SKIPPED_IDS, encodeTriggerIds(groups))
            .putString(SKIPPED_LOCAL, encodeLocalGroups(local)).apply()
    }

    fun groupAt(context: Context, at: Long): Set<String> =
        decodeTriggerIds(nativePrefs(context).getString(GROUPS, "{}")!!)[at].orEmpty()

    fun pendingSources(context: Context, at: Long): Set<String> = groupAt(context, at).ifEmpty {
        val saved = org.json.JSONObject(nativePrefs(context).getString(SOURCES, "{}")!!)
        setOfNotNull(saved.optStringOrNull(at.toString()))
    }

    fun removeCancelledTimes(context: Context, previous: BirdAlarm, current: BirdAlarm?) {
        val queue = readUpcomingTriggers(context)
        if (queue.isEmpty()) return
        val prefs = nativePrefs(context)
        val groups = decodeTriggerIds(prefs.getString(GROUPS, "{}")!!)
        val sources = org.json.JSONObject(prefs.getString(SOURCES, "{}")!!)
        val remaining = linkedMapOf<Long, Set<String>>()
        var changed = false
        for (at in queue) {
            val ids = groups[at] ?: setOfNotNull(sources.optStringOrNull(at.toString()))
            if (ids.isEmpty()) return
            if (previous.id in ids && !keepsOccurrence(previous, current, at)) {
                changed = true
                if (ids.size > 1) remaining[at] = ids - previous.id
            } else remaining[at] = ids
        }
        if (!changed) return
        if (remaining.isEmpty()) cancelRegular(context)
        else schedule(context, remaining, queue.first() != remaining.keys.first(),
            prefs.localTimes(LOCAL).retainSources(remaining, ZoneId.systemDefault()))
    }

    fun skip(context: Context, at: Long, ids: Set<String>) {
        val prefs = nativePrefs(context)
        val zone = prefs.getString(ZONE, null)?.let(ZoneId::of) ?: ZoneId.systemDefault()
        var skipped = prefs.localSkips(zone)
        for ((local, sources) in prefs.localTimes(LOCAL).retainSources(mapOf(at to ids), zone)) {
            skipped = skipGroup(skipped, local, sources)
        }
        prefs.edit().saveSkipped(skipped.inZone(zone), skipped)
    }

    /** 有贪睡在等（通知栏或响铃页上点的都算）：这一轮响完不重排，免得把贪睡撤掉。 */
    fun snoozePending(context: Context): Boolean =
        nativePrefs(context).getLong(AlarmSoundService.SNOOZE_UNTIL, 0L) > System.currentTimeMillis()

    fun hasPendingLaunch(context: Context): Boolean = nativePrefs(context).getBoolean("launch_alarm", false)

    fun clearPendingLaunch(context: Context) {
        nativePrefs(context).edit().putBoolean("launch_alarm", false).apply()
    }

    /** 渐响时长写进原生 prefs：响铃那一刻 App 可能没在跑，不能指望响铃时回头问界面要。 */
    fun editFadeIn(context: Context, seconds: Int) =
        nativePrefs(context).edit().putInt("fade_in_seconds", seconds.coerceIn(0, 300))

    internal const val FAILED_RECORDINGS = "failed_recordings"

    internal const val SOUND_SIZES = "sound_sizes"

    fun saveSoundPool(context: Context, library: List<BirdSound>) {
        val failed = library.mapNotNullTo(mutableSetOf()) { if (it.localMissing) it.localPath else null }
        val sizes = org.json.JSONObject()
        val species = org.json.JSONObject()
        val pool = library.mapNotNull { sound ->
            val ref = sound.nativeRef ?: return@mapNotNull null
            species.put(ref, sound.sciName)
            sound.localBytes?.let { sizes.put(ref, it) }
            ref to sound.cnName
        }
        val editor = nativePrefs(context).edit()
        if (sizes.length() == 0) editor.remove(SOUND_SIZES) else editor.putString(SOUND_SIZES, sizes.toString())
        editor.putString("sound_species", species.toString())
        if (failed.isEmpty()) editor.remove(FAILED_RECORDINGS)
        else editor.putStringSet(FAILED_RECORDINGS, failed)
        if (pool.isEmpty()) {
            editor.remove("sound_pool").remove("sound_names")
        } else {
            editor.putString("sound_pool", pool.joinToString("\n") { it.first })
            editor.putString("sound_names", org.json.JSONObject(pool.toMap()).toString())
        }
        editor.apply()
    }
}

internal fun ringActionUri(context: Context) = ringActionUri(nativePrefs(context).getLong(AlarmControl.LAST_TRIGGER, 0L))

private fun ringActionUri(trigger: Long) = android.net.Uri.parse("birdalarm://ring/$trigger")

internal fun matchesRingingRound(trigger: Long, current: Long, asset: String?): Boolean =
    asset != null && trigger > 0 && trigger == current

internal const val TEST_DURATION = 10_000L

internal fun canResumeTest(deadline: Long, elapsed: Long, snoozing: Boolean): Boolean =
    !snoozing && deadline > 0 && deadline - elapsed in -TEST_DURATION..TEST_DURATION
