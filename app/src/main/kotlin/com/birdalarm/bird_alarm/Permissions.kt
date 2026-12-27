package com.birdalarm.bird_alarm

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/** 权限自检的各项。 */
enum class AlarmPermission(val title: String, val purpose: String) {
    Notifications("通知", "响铃、倒计时和下载进度都靠通知"),
    FullScreenIntent("全屏通知", "锁屏时到点直接显示响铃页，而不是一条横幅"),
    ExactAlarm("精确闹钟", "到点准时响，不被系统推迟"),
    Battery("后台不受限", "省电策略不清理后台，整夜也能按时响"),
    NearbyDevices("附近的设备", "HA 离线时用蓝牙设置光闹钟"),
    Schedule("读取课表", "从 Cadence 读取课程，区分有早八和无早八的工作日"),
}

object Permissions {
    private fun NotificationManager.blockedChannel(): String? =
        listOf(AlarmSoundService.CHANNEL_ID, AlarmReceiver.COUNTDOWN_CHANNEL_ID, DownloadNotifier.CHANNEL_ID)
            .firstOrNull { getNotificationChannel(it)?.importance == NotificationManager.IMPORTANCE_NONE }

    fun canSchedule(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    /** 各项权限的当前状态。低于对应 Android 版本的机器视为已开启（系统没有这个开关）。蓝牙只在联动光闹钟时才需要。 */
    fun status(context: Context): Map<AlarmPermission, Boolean> {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val notificationGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val base = mapOf(
            AlarmPermission.Notifications to (notificationGranted && notificationManager.areNotificationsEnabled() &&
                notificationManager.blockedChannel() == null),
            AlarmPermission.FullScreenIntent to (Build.VERSION.SDK_INT < 34 || notificationManager.canUseFullScreenIntent()),
            AlarmPermission.ExactAlarm to canSchedule(context),
            AlarmPermission.Battery to powerManager.isIgnoringBatteryOptimizations(context.packageName),
        )
        return buildMap {
            putAll(base)
            if (Store.settings.lightSync && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                put(AlarmPermission.NearbyDevices, missingBluetooth(context).isEmpty())
            }
            if (Store.alarms.any { it.enabled && it.rule == RepeatRule.ClassSchedule }) {
                put(AlarmPermission.Schedule, hasScheduleProvider(context) && hasScheduleAccess(context))
            }
        }
    }

    /** 打开某一项对应的系统设置页。ROM 上这些 Intent 不一定都在，失败一律退回应用详情页，保证点了有反应。 */
    fun open(activity: Activity, permission: AlarmPermission?) {
        val packageUri = Uri.parse("package:${activity.packageName}")
        val intent = when (permission) {
            AlarmPermission.Notifications -> {
                val manager = activity.getSystemService(NotificationManager::class.java)
                val blocked = if (manager.areNotificationsEnabled()) manager.blockedChannel() else null
                val settings = if (blocked == null) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                else Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, blocked)
                settings.putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            }
            AlarmPermission.FullScreenIntent ->
                if (Build.VERSION.SDK_INT >= 34) Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, packageUri) else appDetails(packageUri)
            AlarmPermission.ExactAlarm ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri) else appDetails(packageUri)
            AlarmPermission.Battery -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
            AlarmPermission.Schedule -> {
                if (!hasScheduleProvider(activity)) return
                val name = MainActivity.CADENCE_READ_PERMISSION
                val requested = nativePrefs(activity).getStringSet("requested_permissions", emptySet()).orEmpty()
                if (name !in requested || activity.shouldShowRequestPermissionRationale(name)) {
                    requestSchedule(activity)
                    return
                }
                appDetails(packageUri)
            }
            AlarmPermission.NearbyDevices -> {
                // 系统还肯弹窗就直接申请，拒绝过多次之后只能去应用详情里开
                val missing = missingBluetooth(activity)
                if (missing.any(activity::shouldShowRequestPermissionRationale)) {
                    activity.requestPermissions(missing.toTypedArray(), 2001)
                    return
                }
                appDetails(packageUri)
            }
            null -> appDetails(packageUri)
        }
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            try {
                activity.startActivity(appDetails(packageUri))
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 打开 App 时依次引导缺的权限（每次只跳一个页面）。Android 14+ 默认不给全屏通知权限，
     * 不开的话锁屏响铃会降级成横幅。
     */
    fun requestMissing(activity: Activity) {
        if (!canSchedule(activity)) {
            open(activity, AlarmPermission.ExactAlarm)
            return
        }
        val prefs = nativePrefs(activity)
        val requested = prefs.getStringSet("requested_permissions", emptySet()).orEmpty()
        // 同一时间只能有一个申请在进行，几项权限合在一次里申请
        val runtime = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Store.settings.lightSync) addAll(missingBluetooth(activity))
        }.filter { it !in requested || activity.shouldShowRequestPermissionRationale(it) }
        if (runtime.isNotEmpty()) {
            // 首次申请和系统禁止再次弹窗时都会返回 false，记录本机已申请过的权限。
            prefs.edit().putStringSet("requested_permissions", requested + runtime).apply()
            activity.requestPermissions(runtime.toTypedArray(), 2001)
            return
        }
        val status = status(activity)
        val next = listOf(AlarmPermission.FullScreenIntent, AlarmPermission.Battery)
            .firstOrNull { status[it] == false } ?: return
        open(activity, next)
    }

    /** 用蓝牙设置光闹钟还缺的权限。只支持 Android 12 及以上：更早的系统在后台扫描蓝牙要“始终允许”的定位权限。 */
    fun missingBluetooth(context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return emptyList()
        return listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            .filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    fun hasScheduleProvider(context: Context): Boolean =
        context.packageManager.resolveContentProvider("click.erikaalk.cadence.schedule", 0) != null

    fun requestSchedule(activity: Activity) {
        if (hasScheduleAccess(activity) || !hasScheduleProvider(activity)) return
        val name = MainActivity.CADENCE_READ_PERMISSION
        val prefs = nativePrefs(activity)
        val requested = prefs.getStringSet("requested_permissions", emptySet()).orEmpty()
        prefs.edit().putStringSet("requested_permissions", requested + name).apply()
        activity.requestPermissions(arrayOf(name), 2002)
    }

    fun hasScheduleAccess(context: Context): Boolean =
        context.checkSelfPermission(MainActivity.CADENCE_READ_PERMISSION) == PackageManager.PERMISSION_GRANTED

    private fun appDetails(packageUri: Uri) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
}
