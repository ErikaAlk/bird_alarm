package com.birdalarm.bird_alarm.ui

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.location.Location
import android.os.SystemClock
import android.os.Build
import android.os.CancellationSignal
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.LocalActivity
import com.birdalarm.bird_alarm.Permissions
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.flowWithLifecycle
import click.erikaalk.coloroskit.components.CoListItem
import click.erikaalk.coloroskit.components.CoTrailing
import com.birdalarm.bird_alarm.BirdCity
import com.birdalarm.bird_alarm.Store
import com.birdalarm.bird_alarm.birdCalendar
import com.birdalarm.bird_alarm.queryData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.round
import java.util.concurrent.TimeUnit

private enum class LocationStep { Request, Waiting, Locate, Failed }

internal fun usableBirdLocation(ageNanos: Long, accuracyMeters: Float) =
    ageNanos in 0L..TimeUnit.MINUTES.toNanos(15) && accuracyMeters > 0f && accuracyMeters <= 20_000f

private fun Location.usable() = hasAccuracy() &&
    usableBirdLocation(SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos, accuracy)

private fun Location.asCity() = BirdCity("当前位置附近", round(latitude * 10) / 10, round(longitude * 10) / 10)

private fun Context.nearbyCity() = callbackFlow<BirdCity> {
    val manager = getSystemService(LocationManager::class.java)
    if (manager == null || checkSelfPermission(ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
        close()
        return@callbackFlow
    }
    if (!LocationManagerCompat.isLocationEnabled(manager)) {
        close()
        return@callbackFlow
    }
    val providers = manager.getProviders(true).filter {
        it == LocationManager.NETWORK_PROVIDER ||
            (Build.VERSION.SDK_INT >= 31 && it == LocationManager.FUSED_PROVIDER)
    }
    if (providers.isEmpty()) {
        close()
        return@callbackFlow
    }
    // 粗略定位可能被系统限频。按开机时间比较，避免手动校时影响记录有效期。
    val recent = providers.mapNotNull { manager.getLastKnownLocation(it) }
        .filter { it.usable() }.maxByOrNull { it.elapsedRealtimeNanos }
    if (recent != null) {
        trySend(recent.asCity())
        close()
        return@callbackFlow
    }
    val signals = providers.map { CancellationSignal() }
    var remaining = providers.size
    providers.forEachIndexed { index, provider ->
        LocationManagerCompat.getCurrentLocation(manager, provider, signals[index],
            ContextCompat.getMainExecutor(this@nearbyCity)) { location ->
            if (location != null && location.usable()) trySend(location.asCity())
            if (--remaining == 0) close()
        }
    }
    awaitClose { signals.forEach { it.cancel() } }
}

@Composable
internal fun LocalLocation(manualAction: (() -> Unit)? = null, onReady: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ready by rememberUpdatedState(onReady)
    var step by rememberSaveable { mutableStateOf(LocationStep.Request) }
    var status by rememberSaveable { mutableStateOf("正在请求位置权限…") }
    var manual by rememberSaveable { mutableStateOf(false) }
    fun failed(message: String) {
        status = message
        step = LocationStep.Failed
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) step = LocationStep.Locate
        else failed("未获得位置权限，可以手动选择城市")
    }
    LaunchedEffect(step) {
        when (step) {
            LocationStep.Request -> {
                status = "正在请求位置权限…"
                step = LocationStep.Waiting
                permission.launch(ACCESS_COARSE_LOCATION)
            }
            LocationStep.Locate -> {
                status = "正在获取大致位置…"
                val city = flow {
                    emit(withTimeoutOrNull(30_000) { context.nearbyCity().firstOrNull() })
                }.flowWithLifecycle(lifecycle).first()
                if (city == null) {
                    val manager = context.getSystemService(LocationManager::class.java)
                    failed(when {
                        context.checkSelfPermission(ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
                            "未获得位置权限，可以手动选择城市"
                        manager == null || !LocationManagerCompat.isLocationEnabled(manager) ->
                            "请打开手机定位或手动选择城市"
                        else -> "手机暂时没有可用的位置记录，请重新定位或手动选择城市"
                    })
                } else {
                    queryData(::failed) {
                        val months = withContext(Dispatchers.IO) {
                            birdCalendar(city) { status = "正在读取 ${it} 月的观鸟记录（共 12 个月）" }
                        }
                        if (months.values.any { it.isNotEmpty() }) {
                            Store.useCity(city, months)
                            ready()
                        } else failed("附近暂无观鸟记录，请选择其他城市")
                    }
                }
            }
            LocationStep.Waiting, LocationStep.Failed -> Unit
        }
    }
    Column {
        StatusLine(status)
        if (step == LocationStep.Failed || manualAction != null) {
            CardGroup {
                if (step == LocationStep.Failed) {
                    if (activity != null && context.checkSelfPermission(ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
                        !activity.shouldShowRequestPermissionRationale(ACCESS_COARSE_LOCATION)) {
                        row { p -> CoListItem("打开应用权限设置", p, onClick = { Permissions.open(activity, null) }) }
                    }
                    row { p -> CoListItem("重新定位", p, onClick = { step = LocationStep.Request }) }
                }
                row { p -> CoListItem("手动选择城市", p, trailing = CoTrailing.Status("选择", arrow = false),
                    onClick = manualAction ?: { manual = true }) }
                if (manualAction != null && Store.city.isNotBlank()) {
                    row { p -> CoListItem("沿用上次的观鸟记录", p, summary = Store.city, onClick = {
                        Store.setDawnOption(com.birdalarm.bird_alarm.LOCAL, true)
                        ready()
                    }) }
                }
            }
        }
    }
    if (manual) CitySheet(onReady = onReady) { manual = false }
}
