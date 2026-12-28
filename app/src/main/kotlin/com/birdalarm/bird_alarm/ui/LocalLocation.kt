package com.birdalarm.bird_alarm.ui

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.LifecycleResumeEffect
import click.erikaalk.coloroskit.components.*
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.BirdPlace
import com.birdalarm.bird_alarm.LOCAL
import com.birdalarm.bird_alarm.Permissions
import com.birdalarm.bird_alarm.Store

internal enum class PlaceSheet { Locate, City }

/** 从系统设置页回来后重新读取位置权限。 */
@Composable
internal fun rememberLocationGranted(): Boolean {
    val activity = LocalActivity.current ?: return false
    var granted by remember { mutableStateOf(BirdPlace.granted(activity)) }
    LifecycleResumeEffect(activity) {
        granted = BirdPlace.granted(activity)
        onPauseOrDispose { }
    }
    return granted
}

/** 所在地一行：显示当前地点或更新进度，可在跟随定位和固定城市之间切换。 */
@Composable
internal fun PlaceRow(position: CoCardPosition, enabled: Boolean = true, open: (PlaceSheet) -> Unit) {
    val follow = Store.followPlace
    MenuRow("所在地", position, if (follow) "跟随定位" else "固定城市", listOf(
        CoMenuItem("跟随手机定位", checked = follow) { open(PlaceSheet.Locate) },
        CoMenuItem("选择城市", checked = !follow) { open(PlaceSheet.City) },
    ), summary = BirdPlace.status.ifBlank { Store.city }, enabled = enabled)
}

@Composable
internal fun PlaceSheets(sheet: PlaceSheet?, enable: Boolean?, change: (PlaceSheet?) -> Unit) {
    when (sheet) {
        PlaceSheet.City -> CitySheet(enable) { change(null) }
        PlaceSheet.Locate -> CoBottomSheet(onDismissRequest = {
            BirdPlace.cancel()
            change(null)
        }, grouped = true) {
            val close = LocalCoBottomSheetClose.current
            CoPanelTitleBar("所在地", dismiss = CoBarAction("取消", onClick = close, text = "取消"))
            Column(Modifier.padding(top = CoTokens.List.cardGapMin, bottom = CoTokens.List.listBottomPadding)) {
                LocalLocation(enable, chooseCity = {
                    BirdPlace.cancel()
                    change(PlaceSheet.City)
                }) { close() }
                Footer("经纬度保留一位小数后发给 iNaturalist。跟随定位时，打开应用会检查位置，离开原所在地约 50 公里后更新当地鸟类。响铃时无需定位。")
            }
        }
        null -> Unit
    }
}

/** 已授权时直接定位，未授权时申请权限。从系统设置开启权限或定位后自动继续。 */
@Composable
internal fun LocalLocation(enable: Boolean?, chooseCity: () -> Unit, onReady: () -> Unit) {
    val activity = LocalActivity.current ?: return
    val ready by rememberUpdatedState(onReady)
    val completed = BirdPlace.completed
    val initial = remember { completed }
    var requested by rememberSaveable { mutableStateOf(false) }
    var inSettings by rememberSaveable { mutableStateOf(false) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        if (granted) BirdPlace.locate(activity, enable)
    }
    fun request() {
        if (BirdPlace.granted(activity)) BirdPlace.locate(activity, enable)
        else {
            BirdPlace.cancel()
            Permissions.recordRequest(activity, listOf(ACCESS_COARSE_LOCATION))
            permission.launch(ACCESS_COARSE_LOCATION)
        }
    }
    LaunchedEffect(completed) { if (completed != initial) ready() }
    LaunchedEffect(Unit) {
        if (!requested) {
            requested = true
            request()
        }
    }
    LifecycleResumeEffect(activity) {
        if (inSettings) {
            inSettings = false
            if (BirdPlace.granted(activity)) {
                denied = false
                BirdPlace.locate(activity, enable)
            }
        }
        onPauseOrDispose { }
    }
    Column {
        StatusLine(when {
            denied -> "未获得位置权限"
            BirdPlace.status.isNotBlank() -> BirdPlace.status
            else -> "等待位置授权…"
        })
        CardGroup {
            if (!BirdPlace.updating && (denied || BirdPlace.status.isNotBlank())) {
                when {
                    denied && !activity.shouldShowRequestPermissionRationale(ACCESS_COARSE_LOCATION) -> row { p ->
                        ExternalRow("开启位置权限", p) {
                            inSettings = true
                            Permissions.open(activity, null)
                        }
                    }
                    !denied && !BirdPlace.locationOn(activity) -> row { p ->
                        ExternalRow("打开手机定位", p) {
                            inSettings = true
                            activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                        }
                    }
                    else -> row { p -> CoListItem("重新定位", p, onClick = ::request) }
                }
            }
            row { p -> CoListItem("选择城市", p, onClick = chooseCity) }
            if (enable == true && !Store.seasonal && Store.city.isNotBlank()) {
                row { p -> CoListItem("沿用上次的观鸟记录", p, summary = Store.city, onClick = {
                    BirdPlace.cancel()
                    Store.setDawnOption(LOCAL, true)
                    ready()
                }) }
            }
        }
    }
}
