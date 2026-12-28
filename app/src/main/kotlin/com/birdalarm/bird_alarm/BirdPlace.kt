package com.birdalarm.bird_alarm

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.round

/** 观鸟记录覆盖周围 100 公里，离开查询中心 50 公里后重新查询。 */
private const val MOVED_KM = 50.0

/** 这个距离内没有城市时，所在地显示“当前位置”。 */
private const val CITY_KM = 200.0

private fun BirdCity.distanceKm(other: BirdCity): Double {
    val across = abs(lng - other.lng).let { minOf(it, 360 - it) }
    val east = across * cos(Math.toRadians((lat + other.lat) / 2))
    return hypot(lat - other.lat, east) * 111.2
}

internal fun BirdCity.movedFrom(center: BirdCity?) = center == null || distanceKm(center) >= MOVED_KM

/** 坐标保留一位小数，名称取 [cities] 中最近的城市。 */
internal fun currentPlace(latitude: Double, longitude: Double, cities: List<BirdCity>): BirdCity {
    val here = BirdCity("当前位置", latitude, longitude)
    val nearest = cities.minByOrNull(here::distanceKm)?.takeIf { here.distanceKm(it) <= CITY_KM }
    return BirdCity(nearest?.name ?: here.name, round(latitude * 10) / 10, round(longitude * 10) / 10)
}

/** 内置城市表，每项依次为名称、纬度、经度。数据来自 GeoNames。 */
internal fun parseCities(json: String): List<BirdCity> {
    val array = JSONArray(json)
    return List(array.length()) { i -> array.getJSONArray(i).let { BirdCity(it.getString(0), it.getDouble(1), it.getDouble(2)) } }
}

internal fun usableBirdLocation(ageNanos: Long, accuracyMeters: Float) =
    ageNanos in 0L..TimeUnit.MINUTES.toNanos(15) && accuracyMeters > 0f && accuracyMeters <= 20_000f

private fun Location.usable() = hasAccuracy() &&
    usableBirdLocation(SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos, accuracy)

private fun Context.nearbyLocation() = callbackFlow<Location> {
    val manager = getSystemService(LocationManager::class.java)
    if (checkSelfPermission(ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED ||
        !LocationManagerCompat.isLocationEnabled(manager)) {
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
        trySend(recent)
        close()
        return@callbackFlow
    }
    val signals = providers.map { CancellationSignal() }
    var remaining = providers.size
    providers.forEachIndexed { index, provider ->
        LocationManagerCompat.getCurrentLocation(manager, provider, signals[index],
            ContextCompat.getMainExecutor(this@nearbyLocation)) { location ->
            if (location != null && location.usable()) trySend(location)
            if (--remaining == 0) close()
        }
    }
    awaitClose { signals.forEach { it.cancel() } }
}

/** 所在地与当地观鸟记录的唯一更新入口。只在主线程调用，同一时间只有一次更新。 */
internal object BirdPlace {
    /** 查询进度或失败原因，空白表示没有需要显示的内容。 */
    var status by mutableStateOf("")
        private set
    var updating by mutableStateOf(false)
        private set
    /** 用户发起的更新每成功一次就加一。 */
    var completed by mutableIntStateOf(0)
        private set
    private var job: Job? = null
    private var checkedAt: Long? = null

    fun granted(context: Context) =
        context.checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun locationOn(context: Context) =
        LocationManagerCompat.isLocationEnabled(context.getSystemService(LocationManager::class.java))

    /** [enable] 为 null 时保留“按所在地和季节选鸟”的当前状态。 */
    fun locate(context: Context, enable: Boolean?) = start("正在获取大致位置…") {
        val place = locateNow(context)
        if (place == null) {
            status = when {
                !granted(context) -> "未获得位置权限"
                !locationOn(context) -> "手机定位已关闭"
                else -> "暂时无法获取位置，请重新定位或选择城市"
            }
        } else if (apply(place, follow = true, enable)) completed++
    }

    fun choose(city: BirdCity, enable: Boolean?) = start("正在查询…") {
        if (apply(city, follow = false, enable)) completed++
    }

    /** 授权持续有效。回到前台时检查位置，离开原所在地后更新观鸟记录。 */
    fun follow(context: Context, opened: Boolean = false) {
        if (updating || !Store.followPlace || Store.city.isBlank() || !(Store.seasonal || opened)) return
        if (!granted(context) || !locationOn(context)) return
        val now = SystemClock.elapsedRealtime()
        if (status.isBlank() && checkedAt?.let { now - it < TimeUnit.MINUTES.toMillis(15) } == true) return
        start("") {
            val place = locateNow(context) ?: return@start
            val moved = place.movedFrom(Store.place)
            if (apply(place, follow = true, enable = null) && moved) {
                Store.toast("所在地已更新，可在“当地鸟鸣”中下载附近的鸟鸣")
            }
        }
    }

    fun cancel() {
        job?.cancel()
        updating = false
        status = ""
    }

    private fun start(message: String, work: suspend () -> Unit) {
        job?.cancel()
        status = message
        updating = true
        job = Store.scope.launch {
            queryData({ status = it }) { work() }
            updating = false
        }
    }

    private suspend fun locateNow(context: Context): BirdCity? {
        val location = withTimeoutOrNull(30_000) { context.nearbyLocation().firstOrNull() } ?: return null
        checkedAt = SystemClock.elapsedRealtime()
        return withContext(Dispatchers.IO) {
            val cities = parseCities(context.assets.open("data/cities.json").use { it.readBytes().decodeToString() })
            currentPlace(location.latitude, location.longitude, cities)
        }
    }

    private suspend fun apply(place: BirdCity, follow: Boolean, enable: Boolean?): Boolean {
        val months = if (!place.movedFrom(Store.place)) null else withContext(Dispatchers.IO) {
            birdCalendar(place) { status = "正在读取 $it 月的观鸟记录（共 12 个月）" }
        }
        if (months != null && months.values.all { it.isEmpty() }) {
            status = "附近暂无观鸟记录，请选择其他城市"
            return false
        }
        Store.usePlace(place, months, follow, enable)
        status = ""
        return true
    }
}
