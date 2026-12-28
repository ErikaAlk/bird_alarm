package com.birdalarm.bird_alarm.ui

import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.LifecycleResumeEffect
import click.erikaalk.coloroskit.components.CoButton
import click.erikaalk.coloroskit.components.CoListItem
import click.erikaalk.coloroskit.components.CoTrailing
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.AlarmPermission
import com.birdalarm.bird_alarm.Permissions
import com.birdalarm.bird_alarm.Store

@Composable
internal fun SetupPermissions(exit: (() -> Unit)?, onNext: () -> Unit) {
    val activity = LocalActivity.current ?: return
    val permissions = rememberPermissionChecks(activity)
    BirdPage(GUIDE_TITLE, onBack = exit, largeTitle = false) {
        item(key = "status") { SetupHeader(1, "让鸟鸣准时响起") }
        item(key = "list") { PermissionList(activity, permissions, compact = true) }
        val next = permissions.status.entries.firstOrNull { !it.value && !(it.key == AlarmPermission.Schedule && permissions.noProvider) }?.key
        groupGap("nextGap")
        item(key = "next") {
            CoButton(
                if (next == null) "下一步" else "开启${next.title}",
                { if (next == null) onNext() else Permissions.open(activity, next) },
                Modifier.fillMaxWidth().padding(horizontal = CoTokens.List.cardMarginH),
            )
        }
        if (next != null) {
            groupGap("skip")
            stepButton("稍后设置", secondary = true, action = onNext)
        }
    }
}

internal class PermissionChecks(
    val status: Map<AlarmPermission, Boolean>,
    val noProvider: Boolean,
) {
    val missing = status.count { !it.value }
    val summary = if (missing == 0) "所需权限已全部开启" else "有 $missing 项未开启"
}

@Composable
internal fun rememberPermissionChecks(activity: Activity): PermissionChecks {
    var version by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(activity) {
        version++
        onPauseOrDispose { }
    }
    return remember(activity, version, Store.alarms, Store.settings.lightSync, Store.seasonal, Store.followPlace) {
        val status = Permissions.status(activity)
        PermissionChecks(status, status[AlarmPermission.Schedule] == false && !Permissions.hasScheduleProvider(activity))
    }
}

@Composable
internal fun PermissionList(activity: Activity, checks: PermissionChecks, compact: Boolean = false) {
    CardGroup {
        checks.status.forEach { (permission, granted) ->
            val unavailable = permission == AlarmPermission.Schedule && checks.noProvider
            row { position ->
                CoListItem(
                    permission.title, position,
                    summary = when {
                        unavailable -> "请安装或启用 Cadence。读不到课表时，工作日按早八时间响铃。"
                        granted && compact -> null
                        granted -> permission.purpose
                        else -> permission.missingImpact
                    },
                    trailing = when {
                        unavailable -> CoTrailing.Status("不可用", arrow = false)
                        granted -> CoTrailing.Status("已开启", arrow = false)
                        else -> CoTrailing.Status("去开启")
                    },
                    onClick = if (granted || unavailable) null else ({ Permissions.open(activity, permission) }),
                )
            }
        }
    }
}

private val AlarmPermission.missingImpact: String
    get() = when (this) {
        AlarmPermission.Notifications -> "响铃操作、倒计时或下载进度可能无法显示"
        AlarmPermission.FullScreenIntent -> "锁屏时无法自动显示全屏响铃页面"
        AlarmPermission.ExactAlarm -> "开启后才能安排响铃和贪睡提醒"
        AlarmPermission.Battery -> "省电模式可能限制后台运行，影响准时响铃"
        AlarmPermission.NearbyDevices -> "Home Assistant 离线时无法用蓝牙设置光闹钟"
        AlarmPermission.Location -> "换到其他地方后，当地鸟类无法自动更新"
        AlarmPermission.Schedule -> "读不到课表，工作日按早八时间响铃"
    }
