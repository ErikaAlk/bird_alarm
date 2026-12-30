package com.birdalarm.bird_alarm

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import click.erikaalk.coloroskit.components.CoSnackBarState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** 仅在主线程登记需要密钥的查找任务。拿到录音地址后，文件下载独立继续。 */
internal class SpeciesQueries {
    private val requests = mutableStateMapOf<String, Job>()

    operator fun contains(id: String) = id in requests

    fun start(id: String, request: Job) {
        check(id !in requests)
        requests[id] = request
        request.start()
    }

    fun finish(id: String, request: Job) {
        if (requests[id] === request) requests.remove(id)
    }

    fun cancelAll() {
        val previous = requests.values.toList()
        requests.clear()
        previous.forEach { it.cancel() }
    }
}

enum class ThemeMode(val key: String, val label: String) {
    System("system", "跟随系统"),
    Light("light", "浅色"),
    Dark("dark", "深色"),
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.System,
    /** 0 = 关闭渐响。默认开 30 秒：突然满音量太吓人。 */
    val fadeInSeconds: Int = 30,
    val xenoApiKey: String = "",
    val lightSync: Boolean = false,
    val lightWebhook: String = "",
    /** 光闹钟的绑定 ID（12 位十六进制），HA 离线时用蓝牙只连这一盏。空 = 没填。 */
    val lightBindId: String = "",
)

/** 覆盖安装时从 Flutter 版的 SharedPreferences 搬过来的条目：去掉 "flutter." 前缀，只留基本类型。 */
fun flutterEntries(all: Map<String, *>): Map<String, Any> = all
    .filterKeys { it.startsWith("flutter.") }
    .mapKeys { it.key.removePrefix("flutter.") }
    .mapNotNull { (k, v) -> if (v is String || v is Long || v is Int || v is Boolean || v is Float) k to v else null }
    .toMap()

class PrefsStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String) = prefs.getString(key, null)
    override fun putString(key: String, value: String) = prefs.edit().putString(key, value).apply()
    override fun getLong(key: String) = (prefs.all[key] as? Number)?.toLong()
    override fun putLong(key: String, value: Long) = prefs.edit().putLong(key, value).apply()
    override fun remove(key: String) = prefs.edit().remove(key).apply()
}

/**
 * 界面的全部状态和业务。进程级单例：下载途中切页、Activity 重建都不中断。
 * 闹钟真正的执行者是原生引擎（AlarmReceiver / AlarmSoundService），这里只负责算「什么时候响」并交给它（[sync]）。
 */
object Store {
    private const val APP_PREFS = "bird_alarm_app"
    private const val KEY_MIGRATED = "migrated_from_flutter"
    private const val KEY_ALARMS = "bird_alarm_alarms"
    private const val KEY_LIBRARY = "bird_alarm_library"
    private const val KEY_THEME = "bird_alarm_theme_mode"
    private const val KEY_FADE = "bird_alarm_fade_in_seconds"
    private const val KEY_LAST_FADE = "bird_alarm_last_fade_in_seconds"
    private const val KEY_API = "bird_alarm_xeno_api_key"
    internal const val KEY_LIGHT = "bird_alarm_light_sync"
    internal const val KEY_WEBHOOK = "bird_alarm_light_webhook"
    const val KEY_UNLINK = "bird_alarm_light_pending_endpoints"
    const val KEY_UNLINK_RETRY = "bird_alarm_light_unlink_retry_until"
    const val KEY_DIRECT = "bird_alarm_direct_plan"
    internal const val KEY_BIND_ID = "bird_alarm_light_bind_id"
    private val LIGHT_RECHECK = Duration.ofHours(1)
    internal const val KEY_LIGHT_TOLD = "bird_alarm_light_told"
    private val LIGHT_RETRY = Duration.ofMinutes(30)

    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    lateinit var kv: KeyValueStore
        private set
    val scope = MainScope()
    val snackbar = CoSnackBarState()
    private val syncLock = Mutex()
    private val alarmEditLock = Mutex()
    private val apiKeyEditLock = Mutex()
    private val themeEditLock = Mutex()
    private val recordWriteLock = Mutex()
    // 同一个启动过程可能触发补排、首次同步和回到前台，避免反复启动刚崩溃的课表进程。
    private var cadenceRetryAt = 0L
    var scheduleUnavailable by mutableStateOf(false)
        private set
    private val lightLock = Mutex()
    private val downloadLock = Mutex()
    /** 节假日缓存读完才算准备好，在那之前算出来的响铃时间可能不对。 */
    private val calendarReady = CompletableDeferred<Unit>()
    private var scheduledYear = 0
    private var holidayRefresh: Job? = null

    var alarms by mutableStateOf<List<BirdAlarm>>(emptyList())
        private set
    var alarmsReadOnly by mutableStateOf(false)
        private set
    var library by mutableStateOf(BirdAlarmAssets.starters)
        private set
    var libraryReadOnly by mutableStateOf(false)
        private set
    var names by mutableStateOf<List<BirdName>>(emptyList())
        private set
    private var nameIndex: Map<String, BirdName> = emptyMap()
    var settings by mutableStateOf(AppSettings())
        private set
    internal var setupStep by mutableStateOf(SetupStep.Done)
        private set

    internal fun advanceSetup(step: SetupStep) {
        nativePrefs(app).edit().putString(SETUP_KEY, step.name).apply()
        setupStep = step
    }
    internal var city by mutableStateOf("")
        private set
    /** 当前观鸟记录的查询中心。 */
    internal var place: BirdCity? = null
        private set
    internal var followPlace by mutableStateOf(true)
        private set
    internal var seasonal by mutableStateOf(false)
        private set
    internal var chorus by mutableStateOf(false)
        private set
    internal var quiz by mutableStateOf(false)
        private set
    internal var calendar by mutableStateOf<Map<Int, Set<String>>>(emptyMap())
        private set

    private fun loadDawnSettings() {
        val native = nativePrefs(app)
        city = native.getString(CITY, null).orEmpty()
        place = native.placeCenter()
        followPlace = native.followsPlace()
        seasonal = native.getBoolean(LOCAL, false)
        quiz = native.getBoolean(QUIZ, false)
        chorus = native.chorusEnabled()
        if (quiz && native.getBoolean(CHORUS, false)) native.edit().putBoolean(CHORUS, false).apply()
        calendar = (1..12).associateWith { native.localSpecies(it) }
    }

    internal fun setDawnOption(key: String, enabled: Boolean) {
        require(key in setOf(CHORUS, QUIZ, LOCAL))
        val edit = nativePrefs(app).edit().putBoolean(key, enabled)
        if (enabled && key == CHORUS) edit.putBoolean(QUIZ, false)
        if (enabled && key == QUIZ) edit.putBoolean(CHORUS, false)
        edit.apply()
        loadDawnSettings()
    }

    internal fun usePlace(place: BirdCity, months: Map<Int, Set<String>>?, follow: Boolean, enable: Boolean?) {
        val edit = nativePrefs(app).edit().place(place, months).putBoolean(FOLLOW, follow)
        if (enable != null) edit.putBoolean(LOCAL, enable)
        edit.apply()
        loadDawnSettings()
    }
    internal var lightStatus by mutableStateOf(LightStatus(""))
        private set
    private val speciesQueries = SpeciesQueries()
    fun isDownloading(id: String) = id in downloads || id in speciesQueries
    /** 正在下载的：id → 进度 0~1，null = 进度未知（等待下载、转码中）。 */
    var downloads by mutableStateOf<Map<String, Float?>>(emptyMap())
        private set
    var previewing by mutableStateOf<String?>(null)
        private set
    /** 本轮正在响的鸟鸣（原生 prefs 的 ringing_asset）。响铃页只看它：原生停了，页面就收起。 */
    var ringingAsset by mutableStateOf<String?>(null)
        private set
    var activeAlarmId by mutableStateOf<String?>(null)
        private set
    var ringingTrigger by mutableLongStateOf(0L)
        private set
    /** 课表或节假日数据变了就加一，界面据此重算「距离下次响铃」。 */
    var calendarVersion by mutableIntStateOf(0)
        private set
    var xenoQuery by mutableStateOf("cnt:China q:A")
        private set
    var xenoResults by mutableStateOf<List<BirdSound>>(emptyList())
        private set
    private var searchJob by mutableStateOf<Job?>(null)
    val searching get() = searchJob != null

    private var initialized = false
    private var lastLightPush: Pair<String, String>? = null
    private var lightRevision = 0L
    /** 上次用蓝牙写成功的：绑定 ID 和写进去的设置。 */
    private var lastDirect: Pair<String, LightPlan>? = null
    /** 最近一次告诉 HA 或灯的亮灯时刻。闹钟被关掉、跳过或删除后，靠它知道灯是不是正在亮。 */
    private var lightTold: List<Long>
        get() = prefs.getString(KEY_LIGHT_TOLD, null).orEmpty().split(",").mapNotNull { it.toLongOrNull() }
        set(value) = prefs.edit().putString(KEY_LIGHT_TOLD, value.joinToString(",")).apply()
    private var preview: MediaPlayer? = null
    private var previewFromSearch = false

    fun needsLightSync(context: Context): Boolean {
        val saved = context.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
        return (saved.getBoolean(KEY_LIGHT, false) && lightEndpoint(saved.getString(KEY_WEBHOOK, null).orEmpty()) != null) ||
            unlinkDelay(saved) != null
    }

    fun nextLightCheck(context: Context): Duration =
        unlinkDelay(context.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)) ?: LIGHT_RECHECK

    private fun pendingDirect(saved: SharedPreferences, plan: LightPlan? = null): String? {
        val record = saved.getString(KEY_DIRECT, null) ?: return null
        return pendingDirectEndpoint(
            saved.getBoolean(KEY_LIGHT, false), saved.getString(KEY_WEBHOOK, null).orEmpty(),
            saved.getString(KEY_BIND_ID, null).orEmpty(), saved.validUnlinks(),
            JSONObject(record).getString("device"), plan,
        )
    }

    private fun unlinkDelay(saved: SharedPreferences) = unlinkRetryDelay(
        saved.validUnlinks(), saved.getLong(KEY_UNLINK_RETRY, 0L),
        System.currentTimeMillis(), pendingDirect(saved),
    )

    private fun SharedPreferences.validUnlinks() =
        getStringSet(KEY_UNLINK, null).orEmpty().filterTo(linkedSetOf()) { lightEndpoint(it) != null }

    fun init(context: Context, syncOnStart: Boolean = true) {
        if (initialized) return
        initialized = true
        app = context.applicationContext
        prefs = app.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
        kv = PrefsStore(prefs)
        advanceSetup(initialStep(nativePrefs(app).getString(SETUP_KEY, null),
            prefs.contains(KEY_MIGRATED) || prefs.contains(KEY_ALARMS) ||
                app.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE).all.isNotEmpty()))
        migrateFromFlutter()
        settings = readSettings()
        loadDawnSettings()
        val storedAlarms = prefs.getString(KEY_ALARMS, null)
        if (storedAlarms == null) {
            alarms = initialAlarms()
        } else {
            runCatching { BirdAlarm.listFromJson(storedAlarms) }
                .onSuccess { alarms = it }
                .onFailure { alarmsReadOnly = true }
        }
        val savedLibrary = prefs.getString(KEY_LIBRARY, null)?.let { raw ->
            runCatching { BirdSound.savedLibrary(raw) }
        }
        libraryReadOnly = savedLibrary?.isFailure == true
        savedLibrary?.onSuccess { saved ->
            val failed = nativePrefs(app).getStringSet(AlarmControl.FAILED_RECORDINGS, null).orEmpty()
            library = BirdAlarmAssets.starters + saved.map { sound ->
                if (sound.localPath in failed) sound.copy(localMissing = true) else sound
            }
        }
        ringingAsset = AlarmControl.ringingAsset(app)
        if (syncOnStart && ringingAsset == null) {
            val now = System.currentTimeMillis()
            AlarmControl.adjustTimeZone(app)
            restoreSnooze(app, now)
            restoreRegular(app, now)
        }
        if (!libraryReadOnly) updateSoundPool()
        AlarmControl.editFadeIn(app, settings.fadeInSeconds).apply()
        scope.launch {
            val today = LocalDate.now()
            withContext(Dispatchers.IO) { ChinaHolidayData.loadCache(kv, today) }
            scheduledYear = today.year
            calendarReady.complete(Unit)
            calendarVersion++
            if (syncOnStart) launch { resync() }
        }
        refreshHolidays()
    }

    private fun refreshHolidays() {
        if (holidayRefresh?.isActive == true) return
        holidayRefresh = scope.launch {
            calendarReady.await()
            if (withContext(Dispatchers.IO) { ChinaHolidayData.refresh(kv, { Http.get(it, 8_000) }) }) {
                calendarVersion++
                syncNow(refill = true)
                scope.launch { pushLight() }
            }
        }
    }

    private fun initialAlarms(): List<BirdAlarm> {
        // 旧版在首次编辑前只把默认闹钟的 ID 写进了引擎。
        val engine = nativePrefs(app)
        val active = engine.getString(AlarmControl.ACTIVE_ID, null)
        val sources = JSONObject(engine.getString(AlarmControl.SOURCES, "{}")!!)
        val alarm = BirdAlarm.initial(active, sources, System.currentTimeMillis())
        val initial = listOf(if (setupStep == SetupStep.Done) alarm else alarm.copy(enabled = false))
        prefs.edit().putString(KEY_ALARMS, BirdAlarm.listToJson(initial)).apply()
        return initial
    }

    /** Flutter 版的数据（闹钟、音库、设置、照片和节假日缓存）只搬一次；原文件留着不删。 */
    private fun migrateFromFlutter() {
        if (prefs.getBoolean(KEY_MIGRATED, false)) return
        val editor = prefs.edit()
        flutterEntries(app.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE).all).forEach { (k, v) ->
            when (v) {
                is String -> editor.putString(k, v)
                is Long -> editor.putLong(k, v)
                is Int -> editor.putLong(k, v.toLong())
                is Boolean -> editor.putBoolean(k, v)
                is Float -> editor.putFloat(k, v)
            }
        }
        editor.putBoolean(KEY_MIGRATED, true).commit()
    }

    private fun readSettings() = AppSettings(
        themeMode = ThemeMode.entries.firstOrNull { it.key == prefs.getString(KEY_THEME, null) } ?: ThemeMode.System,
        fadeInSeconds = kv.getLong(KEY_FADE)?.toInt() ?: 30,
        xenoApiKey = prefs.getString(KEY_API, null).orEmpty(),
        lightSync = prefs.getBoolean(KEY_LIGHT, false),
        lightWebhook = prefs.getString(KEY_WEBHOOK, null).orEmpty(),
        lightBindId = prefs.getString(KEY_BIND_ID, null).orEmpty(),
    )

    private val catalog by lazy {
        scope.launch {
            AvailableBirds.load(app)
            val (list, index) = withContext(Dispatchers.Default) {
                val loaded = loadNames()
                loaded to loaded.associateBy { it.sci }
            }
            nameIndex = index
            names = list
        }
    }

    suspend fun ensureNames() = catalog.join()

    private fun loadNames(): List<BirdName> {
        val array = JSONArray(app.assets.open("data/ioc_names.json").use { it.readBytes().toString(Charsets.UTF_8) })
        check(array.length() > 0) { "内置鸟种名录为空" }
        return (0 until array.length()).map { i ->
            array.getJSONObject(i).let { BirdName(it.optString("sci"), it.optString("display"), it.optString("cn"), it.optString("en")) }
        }
    }

    fun toast(text: String) {
        scope.launch { snackbar.show(text) }
    }

    // ─────────────────────────── 闹钟 ───────────────────────────

    internal const val ALARM_WRITE_ERROR = "无法保存闹钟，原设置未变，请检查设备存储空间"

    private suspend fun writeRecords(key: String, encode: () -> String): Boolean = withContext(Dispatchers.IO) {
        recordWriteLock.withLock {
            val previous = prefs.getString(key, null)
            if (prefs.edit().putString(key, encode()).commit()) return@withLock true
            // commit 失败也会改变进程内的偏好值，其他设置随后写入时会一并保存。
            prefs.edit().putString(key, previous).apply()
            false
        }
    }

    suspend fun saveAlarm(alarm: BirdAlarm) = changeAlarm(alarm.id) { alarm }

    suspend fun setEnabled(id: String, enabled: Boolean) = changeAlarm(id) { it?.copy(enabled = enabled) }

    /** 删除后给出“撤销”，撤销会恢复原来的设置并重新排程。 */
    suspend fun deleteAlarm(id: String): Boolean {
        val removed = alarms.find { it.id == id } ?: return true
        if (!changeAlarm(id) { null }) return false
        scope.launch {
            snackbar.show("已删除闹钟", "撤销") {
                scope.launch { if (!changeAlarm(id) { removed }) toast(ALARM_WRITE_ERROR) }
            }
        }
        return true
    }

    // 离开编辑页时也要完成已提交的写入与排程变更。课表、网络请求不占用编辑锁。
    private suspend fun changeAlarm(id: String, edit: (BirdAlarm?) -> BirdAlarm?): Boolean = withContext(NonCancellable) {
        alarmEditLock.withLock {
            check(!alarmsReadOnly)
            val previous = alarms.find { it.id == id }
            val current = edit(previous)
            if (previous == current) return@withLock true
            val next = when {
                current == null -> alarms.filterNot { it.id == id }
                previous == null -> alarms + current
                else -> alarms.map { if (it.id == id) current else it }
            }
            if (!writeRecords(KEY_ALARMS) { BirdAlarm.listToJson(next) }) return@withLock false
            alarms = next
            applyAlarmChange(previous)
            true
        }
    }

    private fun applyAlarmChange(previous: BirdAlarm?) {
        lightRevision++
        val engine = nativePrefs(app)
        val source = engine.getString(AlarmControl.ACTIVE_ID, null)
        // 贪睡到点后广播可能仍在排队，直到接收到广播或取消时才清除记录。
        if (source != null && engine.contains(AlarmSoundService.SNOOZE_UNTIL) && alarms.none { it.id == source && it.enabled }) {
            cancelSnooze(app)
        }
        // 课表读取期间也可能收到响铃广播。立即移除用户刚取消的时刻，保留其他闹钟的原排程。
        if (previous?.enabled == true) {
            AlarmControl.removeCancelledTimes(app, previous, alarms.find { it.id == previous.id })
        }
        scope.launch {
            syncNow(refill = true)
            pushLight()
        }
    }

    /** 下一次响铃（界面显示用）。 */
    fun nextRingRemaining(millis: Long): Duration? {
        val regular = if (alarmsReadOnly) readUpcomingTriggers(app).firstOrNull { it > millis }
            else nextEnabledOccurrence(alarms, millisToLocal(millis), skipped(), afterMillis = millis)?.first?.epochMillis()
        val snooze = nativePrefs(app).getLong(AlarmSoundService.SNOOZE_UNTIL, 0L)
            .takeIf { it > millis }
        return listOfNotNull(regular, snooze).minOrNull()?.let { Duration.ofMillis(it - millis) }
    }

    fun onTimingChanged() { calendarVersion++ }

    private fun skipped() = AlarmControl.skippedTriggers(app)

    /** 把接下来几次响铃交给原生引擎，再推给光闹钟。 */
    private fun sync() {
        scope.launch {
            syncNow()
            pushLight()
        }
    }

    /** 不是用户改了设置而触发的重排（打开应用、后台复查）。 */
    private suspend fun resync(force: Boolean = false) {
        syncNow()
        pushLight(force)
    }

    /** 只等闹钟排好，光闹钟在后面推。 */
    suspend fun syncAfterRestore() {
        syncNow()
        syncLightSettings()
    }

    suspend fun refreshRegularQueue(clockChanged: Boolean) {
        refreshHolidays()
        if (clockChanged) {
            invalidateLight()
            onTimingChanged()
        }
        syncNow(refill = true, clockChanged = clockChanged)
    }

    private suspend fun syncNow(
        onlyIfChanged: Boolean = false,
        refill: Boolean = false,
        clockChanged: Boolean = false,
    ) = syncLock.withLock {
        // 无法重算时，让引擎按已有队列继续响铃和续排。
        if (alarmsReadOnly) return@withLock
        calendarReady.await()
        val today = LocalDate.now()
        val yearChanged = scheduledYear != today.year
        if (yearChanged) {
            withContext(Dispatchers.IO) { ChinaHolidayData.loadCache(kv, today) }
            scheduledYear = today.year
            calendarVersion++
        }
        if (!refreshSchedule() && onlyIfChanged && !yearChanged) return@withLock
        // 下面这些判断要放在最后一个挂起点之后：等课表的时候可能刚好响铃、贪睡。
        // 编辑或补足队列时若已开始响铃，仍要更新后续正式闹钟。
        // 直接看引擎的状态：后台复查时没有 Activity 在监听，ringingAsset 不会更新
        val ringing = AlarmControl.ringingAsset(app) != null
        if (!refill && ringing) return@withLock
        // 精确广播到点后可能仍在主线程队列里。后台刷新不得提前消费本轮。
        val now = System.currentTimeMillis()
        val first = readUpcomingTriggers(app).firstOrNull()
        val pending = first?.takeIf { awaitingDelivery(it, now) }
        val sources = pending?.let { AlarmControl.pendingSources(app, it) }.orEmpty()
        // 旧版未保存来源的广播仍需正常送达。
        if (pending != null && sources.isEmpty()) return@withLock
        val times = regularQueue(alarms, now, skipped(), pending, sources)
        if (times.isEmpty()) {
            AlarmControl.cancelRegular(app)
        } else {
            val next = times.keys.first()
            val arm = next != pending && (!ringing || clockChanged || first != next)
            AlarmControl.schedule(app, times, arm, localGroups(times, alarms, ZoneId.systemDefault()))
        }
    }

    /** 从后台回到前台：课表可能在 Cadence 里改过（也可能刚授了读课表权限），变了就重排；没变也补推一次光闹钟。 */
    fun refreshOnResume() {
        if (!initialized) return
        refreshHolidays()
        refreshRecordings()
        if (ringingAsset != null) return
        if (setupStep == SetupStep.Done) BirdPlace.follow(app)
        scope.launch {
            syncNow(onlyIfChanged = true)
            pushLight()
        }
    }

    /**
     * 从 Cadence 读今天起 14 天的课（它一次最多给 8 天，分两段读）。没装 Cadence、没授权时当「不知道」，
     * 按 [scheduleDayOf] 的兜底规则走。有变化返回 true。
     */
    private suspend fun refreshSchedule(): Boolean {
        if (alarms.none { it.enabled && it.rule == RepeatRule.ClassSchedule }) {
            scheduleUnavailable = false
            return false
        }
        val today = LocalDate.now()
        val zone = ZoneId.systemDefault()
        val (days, unavailable) = withContext(Dispatchers.IO) {
            val cache = app.getSharedPreferences("cadence_first_classes", Context.MODE_PRIVATE)
            if (!Permissions.hasScheduleAccess(app) || !Permissions.hasScheduleProvider(app)) {
                cache.edit().clear().apply()
                return@withContext emptyMap<LocalDate, Int>() to true
            }
            val saved = cache.all
            val weeks = readCadence(today, zone)
            val next = scheduleWeek(today, weeks.first, zone, saved) +
                scheduleWeek(today.plusDays(7), weeks.second, zone, saved)
            if (weeks.first != null || weeks.second != null) {
                val edit = cache.edit().clear().putString("zone", zone.id)
                next.forEach { (date, minute) -> edit.putInt(date.toString(), minute) }
                edit.apply()
            }
            next to (weeks.first == null || weeks.second == null)
        }
        scheduleUnavailable = unavailable
        return CadenceSchedule.replace(days).also { if (it) calendarVersion++ }
    }

    // 接口约定见 Cadence 仓库的 docs/对外接口.md
    private fun readCadence(first: LocalDate, zone: ZoneId): Pair<List<Long>?, List<Long>?> {
        if (android.os.SystemClock.elapsedRealtime() < cadenceRetryAt) return null to null
        val weeks = arrayOfNulls<List<Long>>(2)
        val classes = Uri.parse("content://click.erikaalk.cadence.schedule/classes")
        try {
            // 课表进程退出时不能让系统连带终止响铃服务。两周共用同一连接。
            val provider = app.contentResolver.acquireUnstableContentProviderClient(classes) ?: return null to null
            provider.use {
                for (index in weeks.indices) {
                    val offset = index * 7L
                    val from = first.plusDays(offset).atStartOfDay(zone).toInstant().toEpochMilli()
                    val to = first.plusDays(offset + 7).atStartOfDay(zone).toInstant().toEpochMilli()
                    val uri = classes.buildUpon().appendQueryParameter("from", from.toString())
                        .appendQueryParameter("to", to.toString()).build()
                    weeks[index] = provider.query(uri, null, null, null, null)?.use { c ->
                        val column = c.getColumnIndexOrThrow("start_ms")
                        buildList { while (c.moveToNext()) add(c.getLong(column)) }
                    }
                }
            }
        } catch (error: Exception) {
            if (error is android.os.DeadObjectException) {
                cadenceRetryAt = android.os.SystemClock.elapsedRealtime() + 30_000L
            }
            android.util.Log.w("BirdAlarm", "课表查询中断：${error.javaClass.simpleName}")
        }
        return weeks[0] to weeks[1]
    }

    /** 后台定时复查：HA 可能在推送成功之后才掉线，所以内容没变也重推一次。 */
    suspend fun recheckLight() = resync(force = true)

    private val pendingUnlinks get() = prefs.validUnlinks()

    private suspend fun postLight(url: String, body: String): Int? = try {
        withContext(Dispatchers.IO) { Http.postJson(url, body) }
    } catch (_: IOException) {
        null
    }

    private suspend fun unlinkEndpoint(old: String, plan: LightPlan? = null): Boolean {
        val stop = JSONObject().put("linked", false).put("times", JSONArray()).toString()
        if (postLight(old, stop) != 200) return false
        val editor = prefs.edit().putStringSet(KEY_UNLINK, pendingUnlinks - old)
        if (pendingDirect(prefs, plan) == old) editor.remove(KEY_DIRECT)
        editor.apply()
        lastLightPush = null
        return true
    }

    private suspend fun unlinkPrevious(background: Boolean) {
        val expired = prefs.getLong(KEY_UNLINK_RETRY, 0L) <= System.currentTimeMillis()
        for (old in pendingUnlinks.toList()) {
            if (background && expired && old != pendingDirect(prefs)) continue
            if (old !in pendingUnlinks || old == settings.lightWebhook && settings.lightSync) continue
            if (!unlinkEndpoint(old) && !background) {
                toast("未能通知原来的 HA 停止联动，旧计划可能仍会亮灯")
            }
        }
    }

    /**
     * 把接下来几次响铃对应的「光闹钟开始亮」时刻推给 HA（webhook），由它挑最近一次写进灯里，
     * 所以手机几天不开 App 也照样亮。关掉联动时推 linked=false。内容没变就不重复推，[force] 除外。
     * 推送失败且 HA 离线时，改用手机蓝牙直接写进灯里（[pushDirect]）。
     * 单独一把锁：联网和蓝牙可能要等几十秒，不能挡住排闹钟。
     */
    private suspend fun pushLight(force: Boolean = false): Unit = lightLock.withLock {
        if (savingLight) return@withLock
        if (pendingUnlinks.isNotEmpty()) unlinkPrevious(background = force)
        if (savingLight) return@withLock
        val linked = settings.lightSync
        val url = settings.lightWebhook
        val revision = lightRevision
        val uri = lightEndpoint(url)
        val cancelUri = pendingDirect(prefs)?.let(::lightEndpoint)
        if (cancelUri != null) {
            unlinkDelay(prefs)?.let { LightSync.schedule(app, it) }
            cancelDirectIfOffline(cancelUri, revision, background = force)
            if (revision != lightRevision) return@withLock
        }
        if (!linked || uri == null) {
            // 只保护正在亮的日出，其他旧地址尚未回应不代表未来时刻仍会执行。
            if (!prefs.contains(KEY_DIRECT)) {
                val told = lightTold
                val active = lightTimes(emptyList(), told, System.currentTimeMillis())
                if (active != told) lightTold = active
            }
            val retry = unlinkDelay(prefs)
            if (retry != null) LightSync.schedule(app, retry) else LightSync.cancel(app)
        }
        if (uri == null) {
            lastLightPush = null
            if (linked) lightStatus = LightStatus(lightEndpointError(url) ?: "未填写 webhook 地址")
            return@withLock
        }
        if (!linked) return@withLock
        if (alarmsReadOnly) {
            lightStatus = LightStatus("闹钟记录无法读取，已暂停更新亮灯时间")
            return@withLock
        }
        if (AlarmControl.ringingAsset(app) != null) {
            LightSync.schedule(app, LIGHT_RETRY)
            return@withLock
        }
        val millis = System.currentTimeMillis()
        val times = upcomingLightTimes(alarms, skipped(), lightTold, millis)
        LightSync.schedule(app, lightCheckDelay(times, millis, LIGHT_RECHECK))
        val body = JSONObject().put("linked", linked).put("times", JSONArray(times.map { it / 1000 })).toString()
        val request = url to body
        if (!force && request == lastLightPush) return@withLock
        lastLightPush = null
        // 旧版已保存的 HTTP 地址可能受系统策略限制，保留原有蓝牙计划和复查。
        val blocked = Http.transportError(uri)
        val code = if (blocked == null) postLight(url, body) else null
        if (revision != lightRevision) return@withLock
        val hhmm = LocalTime.now().hhmm()
        if (code == 200) {
            prefs.edit().remove(KEY_DIRECT).apply()
            lastLightPush = request
            lastDirect = null
            lightTold = times
            lightStatus = LightStatus("$hhmm 已推送", times)
            LightSync.schedule(app, unlinkDelay(prefs) ?: LIGHT_RECHECK)
            return@withLock
        }
        lastLightPush = null
        val online = blocked == null && withContext(Dispatchers.IO) { haOnline(uri) }
        if (revision != lightRevision) return@withLock
        if (online) {
            // HA 恢复在线时可能已改过灯。下次转回蓝牙需要读回核对，即使计划没有变化。
            lastDirect = null
            lightStatus = LightStatus(if (code == null) "$hhmm 推送失败，稍后自动重试" else "$hhmm 推送失败，HA 返回 $code")
            LightSync.schedule(app, LIGHT_RETRY)
        } else {
            val delay = pushDirect(force, revision, blocked ?: "HA 离线")
            if (revision == lightRevision) LightSync.schedule(app, delay)
        }
    }

    private fun savedDirect(endpoint: String): LightPlan.On? {
        val saved = JSONObject(prefs.getString(KEY_DIRECT, null) ?: return null)
        if (saved.getString("device") != directDeviceKey(settings.lightBindId, endpoint)) return null
        return LightPlan.On(LocalDateTime.parse(saved.getString("next")), saved.getInt("days"))
    }

    private suspend fun cancelDirectIfOffline(uri: URI, revision: Long, background: Boolean) {
        val expected = savedDirect(uri.toString()) ?: return
        val bindId = settings.lightBindId
        if (withContext(Dispatchers.IO) { haOnline(uri) } || revision != lightRevision) return
        val now = LocalDateTime.now()
        if (expected.isGlowing(now) || glowEnd(lightTold, System.currentTimeMillis()) != null) return
        try {
            writeLightPlan(app, bindId, LightPlan.Off, expected) {
                revision == lightRevision && !expected.isGlowing(LocalDateTime.now())
            }
            if (revision == lightRevision) {
                prefs.edit().remove(KEY_DIRECT).remove(KEY_LIGHT_TOLD).apply()
            }
        } catch (e: LightClockException) {
            if (!background && revision == lightRevision) toast("未能关闭光闹钟：${e.message}")
        }
    }

    /** HA 本身是否在线。经隧道访问时 HA 掉线会得到 502、530 这类状态码，所以只认 200。 */
    private fun haOnline(webhook: URI): Boolean = try {
        Http.get("${webhook.scheme}://${webhook.rawAuthority}/manifest.json", 5_000, followRedirects = false)
        true
    } catch (_: IOException) {
        false
    }

    private fun glowEnd(times: List<Long>, now: Long): Long? =
        times.filter { now - it in 0 until LIGHT_GLOW_MINUTES * 60_000L }.maxOrNull()?.plus(LIGHT_GLOW_MINUTES * 60_000L)

    /** HA 离线时用蓝牙直接设置光闹钟，返回多久之后再复查。 */
    private suspend fun pushDirect(force: Boolean, revision: Long, reason: String): Duration {
        val millis = System.currentTimeMillis()
        val now = millisToLocal(millis)
        val hhmm = now.toLocalTime().hhmm()
        val bindId = settings.lightBindId
        if (bindId.isEmpty()) {
            lightStatus = LightStatus("$hhmm $reason。填写光闹钟绑定 ID 后可用蓝牙设置")
            return LIGHT_RECHECK
        }
        // 等待 HA 回应期间可能跨过候选时刻。只有之前已推送的时刻才可能正在亮灯。
        val told = lightTold
        glowEnd(told, millis)?.let { end ->
            lightStatus = LightStatus("$hhmm $reason。日出结束后用蓝牙设置")
            return Duration.ofMillis(end - millis).plusMinutes(1)
        }
        val pending = upcomingLightTimes(alarms, skipped(), told, millis)
        val times = pending.map(::millisToLocal)
        val plan = lightPlan(times, now)
        if (plan is LightPlan.Glowing) {
            lightStatus = LightStatus("$hhmm $reason。日出结束后用蓝牙设置")
            return Duration.between(now, plan.until).plusMinutes(1)
        }
        // 这一次亮完就要换成下一次的时刻，不等整点的复查
        val programmed = plan.programmedTimes(times).toSet()
        val written = pending.filter { millisToLocal(it) in programmed }
        fun recheck(): Duration {
            val next = written.minOrNull() ?: return LIGHT_RECHECK
            val delay = Duration.ofMillis(next - System.currentTimeMillis()).plusMinutes(LIGHT_GLOW_MINUTES + 1)
            return delay.coerceIn(Duration.ofSeconds(1), LIGHT_RECHECK)
        }
        // 定时复查一定连上灯核对：HA 可能短暂上线过，用旧的时刻改了灯
        if (!force && lastDirect == bindId to plan) return recheck()
        lastDirect = null
        val endpoint = settings.lightWebhook
        val original = if (plan == LightPlan.Off) pendingDirect(prefs, plan) else null
        val previous = savedDirect(original ?: endpoint)
        if (plan == LightPlan.Off && previous == null) {
            lightStatus = LightStatus("$hhmm $reason。暂无本机写入的日出计划")
            return recheck()
        }
        if (original != null && original != endpoint) {
            val old = URI(original)
            if (Http.transportError(old) != null || Http.transportError(URI(endpoint)) != null) {
                lightStatus = LightStatus("$hhmm 无法确认新旧 HA 是否离线，已保留日出计划")
                return LIGHT_RETRY
            }
            val online = withContext(Dispatchers.IO) { haOnline(old) }
            if (revision != lightRevision) return LIGHT_RETRY
            if (online) {
                // 超过普通取消期限后，后台只重试这盏灯仍需撤销的直连计划。
                if (force && prefs.getLong(KEY_UNLINK_RETRY, 0L) <= millis) {
                    val cancelled = unlinkEndpoint(original, plan)
                    if (revision != lightRevision) return LIGHT_RETRY
                    if (cancelled) {
                        lightStatus = LightStatus("$hhmm 原 HA 已确认取消联动")
                        return recheck()
                    }
                }
                lightStatus = LightStatus("$hhmm 原 HA 在线，等待确认取消日出计划")
                return LIGHT_RETRY
            }
        }
        lightStatus = LightStatus("$reason。正在用蓝牙设置光闹钟…")
        try {
            val changed = writeLightPlan(app, bindId, plan, previous.takeIf { plan == LightPlan.Off }) {
                val current = LocalDateTime.now()
                lightRevision == revision && previous?.isGlowing(current) != true && lightPlan(times, current) == plan
            }
            val owned = changed || plan is LightPlan.On && previous != null &&
                previous.next.toLocalTime() == plan.next.toLocalTime() && previous.weekdays == plan.weekdays
            val record = if (plan is LightPlan.On && owned) JSONObject()
                .put("device", directDeviceKey(bindId, endpoint)).put("next", plan.next.toString()).put("days", plan.weekdays).toString() else null
            // 新地址读到相同设置时并未写灯，保留旧地址写入的凭据供取消时核对。
            if (record != null || previous != null) prefs.edit().putString(KEY_DIRECT, record).apply()
            if (!changed && plan == LightPlan.Off && revision == lightRevision) {
                lightStatus = LightStatus("$hhmm 灯上的设置已改变，已保留当前设置")
                lightTold = emptyList()
                return recheck()
            }
        } catch (e: LightClockException) {
            if (lightRevision != revision) return LIGHT_RETRY
            lightStatus = LightStatus("$hhmm $reason。蓝牙设置失败：${e.message}，稍后自动重试")
            return LIGHT_RETRY
        }
        if (lightRevision != revision) return LIGHT_RETRY
        lastDirect = bindId to plan
        lightTold = written
        lightStatus = if (plan is LightPlan.On) LightStatus("$hhmm $reason。已用蓝牙设置", written)
            else LightStatus("$hhmm $reason。已用蓝牙关闭日出唤醒")
        return recheck()
    }

    // ─────────────────────────── 响铃 ───────────────────────────

    /** MainActivity 监听原生 prefs 的 ringing_asset 后调这里。一轮响铃结束（关闭 / 通知里关掉）后重排。 */
    fun onRinging(asset: String?) {
        val prefs = nativePrefs(app)
        activeAlarmId = prefs.getString(AlarmControl.ACTIVE_ID, null)
        ringingTrigger = prefs.getLong(AlarmControl.LAST_TRIGGER, 0L)
        val wasRinging = ringingAsset != null
        ringingAsset = asset
        if (asset != null) {
            stopPreview()
            return
        }
        if (!wasRinging) return
        // 贪睡的那一轮不重排：没有启用的闹钟时重排会把刚排好的贪睡一起撤掉（通知栏和响铃页上的贪睡都算）
        if (!AlarmControl.snoozePending(app)) sync()
    }

    fun isCurrentRing(trigger: Long) = matchesRingingRound(
        trigger, nativePrefs(app).getLong(AlarmControl.LAST_TRIGGER, 0L), AlarmControl.ringingAsset(app),
    )

    fun dismissRinging() = AlarmControl.stopSound(app)

    fun snoozeRinging(trigger: Long) = AlarmControl.snooze(app, trigger)

    /** 正在叫的那只鸟：原生记的是路径，按路径对回音库；Flutter 版留下的旧路径按文件名对。 */
    fun ringingSound(asset: String): BirdSound {
        val path = asset.removePrefix(BirdAlarmAssets.LEGACY_PREFIX)
        return library.firstOrNull { it.nativeRef == path }
            ?: BirdSound("ringing", BirdAlarmAssets.cnNameFor(app, asset), "", "", "")
    }

    fun testAlarm(testAt: Long) {
        if (testAt > 0L) {
            app.startService(AlarmSoundService.cancelTestIntent(app, testAt))
            return
        }
        if (AlarmControl.snoozePending(app)) {
            toast("贪睡结束后可测试闹钟")
            return
        }
        AlarmControl.test(app)
    }

    // ─────────────────────────── 设置 ───────────────────────────

    fun setThemeMode(mode: ThemeMode) {
        scope.launch {
            themeEditLock.withLock {
                if (mode == settings.themeMode) return@withLock
                if (!writeRecords(KEY_THEME) { mode.key }) {
                    toast("无法保存深色模式，请检查设备存储空间")
                    return@withLock
                }
                settings = settings.copy(themeMode = mode)
            }
        }
    }

    fun setFadeIn(seconds: Int) = changeFade { seconds }

    /** 重新打开渐响时还是上次选的时长。 */
    fun setFadeInEnabled(enabled: Boolean) = changeFade { previous ->
        when {
            !enabled -> 0
            previous > 0 -> previous
            else -> prefs.getInt(KEY_LAST_FADE, 30)
        }
    }

    private val fadeEditLock = Mutex()

    private fun changeFade(select: (Int) -> Int) {
        scope.launch {
            fadeEditLock.withLock {
                val previous = settings.fadeInSeconds
                val seconds = select(previous)
                if (previous == seconds) return@withLock
                val error = withContext(Dispatchers.IO) {
                    recordWriteLock.withLock { writeFade(previous, seconds) }
                }
                if (error == null) settings = settings.copy(fadeInSeconds = seconds)
                else toast(error)
            }
        }
    }

    private fun writeFade(previous: Int, seconds: Int): String? {
        val failure = "无法保存渐响设置，请检查设备存储空间"
        val editor = prefs.edit().putLong(KEY_FADE, seconds.toLong())
        val undo = prefs.edit()
        if (prefs.contains(KEY_FADE)) undo.putLong(KEY_FADE, previous.toLong()) else undo.remove(KEY_FADE)
        if (seconds == 0 && previous > 0) {
            editor.putInt(KEY_LAST_FADE, previous)
            if (prefs.contains(KEY_LAST_FADE)) undo.putInt(KEY_LAST_FADE, prefs.getInt(KEY_LAST_FADE, 30))
            else undo.remove(KEY_LAST_FADE)
        }
        if (!editor.commit()) {
            undo.apply()
            return failure
        }
        // 首次解锁前由响铃服务读取独立副本。任一写入失败都要恢复进程内已改变的值。
        val original = NativeAlarmPlayer.fadeInSeconds(app)
        if (AlarmControl.editFadeIn(app, seconds).commit()) return null
        AlarmControl.editFadeIn(app, original).apply()
        return if (undo.commit()) failure else "渐响设置未能完整保存，请释放存储空间后重新设置"
    }

    suspend fun setApiKey(key: String): Boolean = withContext(NonCancellable) {
        apiKeyEditLock.withLock {
            val value = key.trim()
            if (value == settings.xenoApiKey) return@withLock true
            if (!writeRecords(KEY_API) { value }) return@withLock false
            cancelSearch()
            speciesQueries.cancelAll()
            AvailableBirds.keyChanged()
            settings = settings.copy(xenoApiKey = value)
            true
        }
    }

    fun invalidateLight() {
        lightRevision++
        lastLightPush = null
        lastDirect = null
    }

    // 先在系统登记复查。首次联网或蓝牙连接期间进程退出，仍能继续同步。
    private fun syncLightSettings() {
        if (needsLightSync(app)) LightSync.schedule(app, nextLightCheck(app))
        scope.launch { pushLight() }
    }

    internal const val LIGHT_WRITE_ERROR = "无法保存光闹钟设置，原设置未变，请检查设备存储空间"
    var savingLight by mutableStateOf(false)
        private set

    suspend fun setLightSync(enabled: Boolean) = changeLight { copy(lightSync = enabled) }

    suspend fun setWebhook(url: String) = changeLight { copy(lightWebhook = url.trim()) }

    /** [bindId] 已经过 [LightProtocol.normalizeBindId]，空 = 清掉。 */
    suspend fun setLightBindId(bindId: String) = changeLight { copy(lightBindId = bindId) }

    private suspend fun changeLight(edit: AppSettings.() -> AppSettings): Boolean = withContext(NonCancellable) {
        if (savingLight) return@withContext false
        val current = settings
        val next = current.edit()
        if (current == next) return@withContext true
        // 先让扫描、连接中的旧请求失效，再等待它们释放设备。
        val interrupted = lightLock.isLocked
        invalidateLight()
        savingLight = true
        val saved = try {
            // 等正在进行的同步交还设备记录，防止旧地址的取消结果覆盖本次保存。
            lightLock.withLock {
                withContext(Dispatchers.IO) {
                    recordWriteLock.withLock { writeLightSettings(current, next) }
                }
            }
        } finally {
            savingLight = false
            LocalLightHistory.refresh(prefs)
        }
        if (saved) {
            settings = settings.edit()
            lightStatus = LightStatus(if (next.lightSync && next.lightWebhook.isEmpty()) "未填写 webhook 地址" else "")
            syncLightSettings()
        } else if (interrupted && needsLightSync(app)) {
            LightSync.schedule(app, LIGHT_RETRY)
        }
        saved
    }

    private fun writeLightSettings(current: AppSettings, next: AppSettings): Boolean {
        val editor = prefs.edit()
        val undo = prefs.edit()
        if (current.lightSync != next.lightSync) {
            editor.putBoolean(KEY_LIGHT, next.lightSync)
            if (prefs.contains(KEY_LIGHT)) undo.putBoolean(KEY_LIGHT, current.lightSync) else undo.remove(KEY_LIGHT)
        }
        if (current.lightWebhook != next.lightWebhook) {
            editor.putString(KEY_WEBHOOK, next.lightWebhook)
            undo.putString(KEY_WEBHOOK, prefs.getString(KEY_WEBHOOK, null))
        }
        if (current.lightBindId != next.lightBindId) {
            editor.putString(KEY_BIND_ID, next.lightBindId)
            undo.putString(KEY_BIND_ID, prefs.getString(KEY_BIND_ID, null))
        }
        if (current.lightWebhook != next.lightWebhook || current.lightBindId != next.lightBindId) {
            editor.remove(KEY_LIGHT_TOLD)
            undo.putString(KEY_LIGHT_TOLD, prefs.getString(KEY_LIGHT_TOLD, null))
        }
        if (current.lightSync != next.lightSync || current.lightWebhook != next.lightWebhook) {
            var pending = pendingUnlinks
            if (current.lightSync && lightEndpoint(current.lightWebhook) != null) pending += current.lightWebhook
            if (next.lightSync) pending -= next.lightWebhook
            editor.saveUnlinks(pending)
            undo.putStringSet(KEY_UNLINK, prefs.getStringSet(KEY_UNLINK, null))
            if (prefs.contains(KEY_UNLINK_RETRY)) undo.putLong(KEY_UNLINK_RETRY, prefs.getLong(KEY_UNLINK_RETRY, 0L))
            else undo.remove(KEY_UNLINK_RETRY)
        }
        if (editor.commit()) return true
        undo.apply()
        return false
    }

    // HA 只下发未来 24 小时的日出。手机直连写入的星期计划会持续重复，需独立核对。
    private fun SharedPreferences.Editor.saveUnlinks(pending: Set<String>) {
        putStringSet(KEY_UNLINK, pending)
        if (pending.isEmpty()) remove(KEY_UNLINK_RETRY)
        else putLong(KEY_UNLINK_RETRY, System.currentTimeMillis() + Duration.ofDays(1).toMillis())
    }

    // ─────────────────────────── 鸟鸣库 ───────────────────────────

    private val libraryLock = Mutex()
    private var recordingCheck: kotlinx.coroutines.Job? = null

    private fun refreshRecordings() {
        if (libraryReadOnly) return
        recordingCheck?.cancel()
        recordingCheck = scope.launch {
            libraryLock.withLock {
                val snapshot = library
                val refreshed = withContext(Dispatchers.IO) { snapshot.map { it.recheckRecording() } }
                if (refreshed != snapshot) {
                    library = refreshed
                    updateSoundPool()
                }
            }
        }
    }

    private val bySpecies by androidx.compose.runtime.derivedStateOf {
        buildMap<String, BirdSound> {
            for (sound in library) {
                if (sound.sciName.isBlank() || !sound.playable) continue
                val current = get(sound.sciName)
                if (current == null || current.nativeRef == null && sound.nativeRef != null) put(sound.sciName, sound)
            }
        }
    }

    fun soundFor(bird: BirdName): BirdSound? = bySpecies[bird.sci]

    private fun canEditLibrary(): Boolean {
        if (!libraryReadOnly) return true
        toast("音库记录无法读取，请从完整备份恢复")
        return false
    }

    private const val LIBRARY_WRITE_ERROR = "无法保存音库记录，请检查设备存储空间"

    private suspend fun changeLibrary(
        newFile: File? = null,
        onDeleted: (suspend (List<BirdSound>) -> Unit)? = null,
        change: (List<BirdSound>) -> List<BirdSound>,
    ): Boolean = libraryLock.withLock {
        check(!libraryReadOnly)
        val next = change(library)
        if (next === library) return@withLock true
        // 主线程在等待磁盘写入前先排除待删除的路径，到点广播只能选取保留的录音。
        if (onDeleted != null) AlarmControl.saveSoundPool(app, next)
        if (!writeRecords(KEY_LIBRARY) { BirdSound.listToJson(next.filterNot { it.builtIn }) }) {
            if (onDeleted != null) updateSoundPool()
            if (newFile != null) withContext(Dispatchers.IO) { java.nio.file.Files.deleteIfExists(newFile.toPath()) }
            return@withLock false
        }
        library = next
        if (onDeleted == null) updateSoundPool() else onDeleted(next)
        true
    }

    internal fun updateCredit(sound: BirdSound, credit: RecordingCredit) {
        if (sound.builtIn || !canEditLibrary()) return
        scope.launch {
            val saved = changeLibrary { records ->
                records.map {
                    if ((it.id == sound.id && it.localPath == sound.localPath) || it.id == "${sound.id}-local") {
                        it.copy(credit = credit)
                    } else it
                }
            }
            if (!saved) toast(LIBRARY_WRITE_ERROR)
        }
    }

    internal fun deleteSounds(selected: List<BirdSound>) {
        if (!canEditLibrary()) return
        val targets = selected.filterNot { it.builtIn }.toSet()
        if (targets.isEmpty()) return
        scope.launch {
            var busy = false
            var failures = 0
            val saved = changeLibrary(onDeleted = { remaining ->
                if (targets.any { it.id == previewing }) stopPreview()
                failures = withContext(Dispatchers.IO) {
                    removeRecordingFiles(targets.toList(), remaining, app.dataDir)
                }
            }) { current ->
                busy = AlarmControl.ringingAsset(app) != null || !current.containsAll(targets) || targets.any {
                    isDownloading(it.id) || isDownloading(it.id.removeSuffix("-local")) || isDownloading("species-${it.sciName}")
                }
                if (busy) current else current.filterNot { it in targets }
            }
            when {
                busy -> toast("录音正在使用或已更新，请稍后重试")
                !saved -> toast(LIBRARY_WRITE_ERROR)
                failures > 0 -> toast("已移除录音，$failures 个文件未能删除")
                else -> toast("已删除 ${targets.size} 条录音")
            }
        }
    }

    private fun updateSoundPool() {
        AlarmControl.saveSoundPool(app, library)
    }

    // 只对曾经不可用的录音做播放器检查。文件重新出现时仍可能只有部分内容。
    private fun BirdSound.recheckRecording(): BirdSound {
        val path = localPath ?: return this
        val checked = checkLocalFile()
        if (!localMissing || checked.localMissing) return checked
        val player = MediaPlayer.create(app, Uri.fromFile(File(path))) ?: return this
        return try {
            if (player.duration > 0 && player.trackInfo.any { it.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO }) checked else this
        } finally {
            player.release()
        }
    }

    private fun markFailedRecording(sound: BirdSound) {
        val path = sound.localPath ?: return
        if (libraryReadOnly) return
        scope.launch {
            libraryLock.withLock {
                val checked = withContext(Dispatchers.IO) { sound.copy(localMissing = true).recheckRecording() }
                if (!checked.localMissing) return@withLock
                library = library.map {
                    if (it.localPath == path) it.copy(localMissing = true) else it
                }
                updateSoundPool()
            }
        }
    }

    fun addSound(sound: BirdSound) {
        if (!canEditLibrary()) return
        scope.launch {
            val saved = changeLibrary { current ->
                if (current.any { it.id == sound.id || it.id == "${sound.id}-local" }) current else current + sound
            }
            if (!saved) toast(LIBRARY_WRITE_ERROR)
        }
    }

    private val audioWorkspace by lazy { AudioWorkspace(app.cacheDir) }

    /** 导入本地音频：拷一份进 App 私有目录（选择器给的 content:// 过后可能就读不到了）。 */
    fun importAudio(uri: Uri, replacingId: String? = null) = scope.launch {
        if (!canEditLibrary()) return@launch
        if (replacingId != null && replacingId in downloads) return@launch
        if (replacingId != null) downloads = downloads + (replacingId to null)
        var failure = "无法读取所选文件，请重新选择"
        try {
            val previous = replacingId?.let { id ->
                checkNotNull(library.firstOrNull { it.id == id && id.startsWith("local-") && it.localPath != null }) {
                    "未找到原录音"
                }
            }
            val sound = withContext(Dispatchers.IO) {
                val display = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "本地音频"
                val id = "local-${java.util.UUID.randomUUID()}"
                val ext = display.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,8}")) }
                val file = File(soundsDir(), if (ext != null) "$id.$ext" else id)
                val pending = File.createTempFile("import-", ".part", audioWorkspace.directory())
                try {
                    checkNotNull(app.contentResolver.openInputStream(uri)) { "无法读取所选文件" }
                        .use { input -> pending.outputStream().use { input.copyTo(it) } }
                    if (previous != null) {
                        check(previous.recheckRecording().localMissing) { "原录音已恢复，可以直接试听" }
                    }
                    check(pending.length() > 0L) { "所选文件为空，请选择有内容的录音" }
                    failure = "录音不完整或格式不受支持，请选择可播放的音频"
                    validateAudio(pending)
                    failure = "无法保存录音，请检查设备存储空间"
                    publishAudio(pending, file)
                } finally {
                    pending.delete()
                }
                val name = display.substringBeforeLast('.')
                BirdSound(replacingId ?: id, name, name, "", "用户上传", localPath = file.absolutePath, localBytes = file.length())
            }
            val saved = changeLibrary(File(checkNotNull(sound.localPath))) { current ->
                if (previous == null) current + sound else current.map { if (it.id == previous.id) sound else it }
            }
            check(saved) { LIBRARY_WRITE_ERROR }
            toast("已导入“${sound.cnName}”")
        } catch (e: Exception) {
            toast("导入失败：${e.audioMessage(failure)}")
        } finally {
            if (replacingId != null) downloads = downloads - replacingId
        }
    }

    private fun soundsDir() = File(app.filesDir, "bird_sounds").apply { mkdirs() }

    internal fun xenoUrl(query: String, perPage: Int): String? {
        val key = settings.xenoApiKey.trim().takeIf { it.isNotEmpty() } ?: return null
        return "https://xeno-canto.org/api/3/recordings?query=${URLEncoder.encode(query, "UTF-8")}&per_page=$perPage&key=${URLEncoder.encode(key, "UTF-8")}"
    }

    internal fun parseXeno(body: String): List<BirdSound> {
        val recordings = JSONObject(body).optJSONArray("recordings") ?: return emptyList()
        return List(recordings.length()) { recordings.getJSONObject(it) }.sortedBy(::recordingRank).mapNotNull { item ->
            val file = recordingUrl(item) ?: return@mapNotNull null
            val sci = "${item.optString("gen")} ${item.optString("sp")}".trim()
            val en = item.optStringOrNull("en") ?: ""
            BirdSound(
                id = "xc-${item.optString("id")}",
                cnName = nameIndex[sci]?.display?.takeIf { it.isNotEmpty() } ?: en.ifEmpty { "xeno-canto 鸟鸣" },
                enName = en, sciName = sci,
                source = "xeno-canto #${item.optString("id")} · ${item.optString("cnt")} · ${item.optString("q")}",
                url = file,
                credit = recordingCredit(item),
            )
        }
    }

    fun cancelSearch() {
        searchJob?.cancel()
        searchJob = null
    }

    fun editQuery(value: String) {
        if (value != xenoQuery) {
            cancelSearch()
            stopPreview()
            xenoResults = emptyList()
            xenoQuery = value
        }
    }

    fun searchXeno(onMissingKey: () -> Unit) {
        val query = xenoQuery.trim()
        if (query.isEmpty() || searching) return
        val url = xenoUrl(query, 50) ?: return onMissingKey()
        stopPreview()
        xenoResults = emptyList()
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                ensureNames()
                val results = withContext(Dispatchers.IO) {
                    val body = Http.get(url)
                    ensureActive()
                    parseXeno(body)
                }
                for (sound in results.distinctBy { it.id }) {
                    ensureActive()
                    val available = withContext(Dispatchers.IO) { Http.hasAudio(checkNotNull(sound.url)) }
                    if (available) xenoResults = xenoResults + sound
                    if (xenoResults.size == 12) break
                }
                if (xenoResults.isEmpty()) toast("无搜索结果")
            } catch (e: Exception) {
                ensureActive()
                toast("查询失败：${e.xenoQueryMessage()}")
            } finally {
                // 同一段文字也可能是重新发起的搜索，旧请求结束时不能清除新请求。
                if (searchJob === coroutineContext.job) searchJob = null
            }
        }
        searchJob = request
        request.start()
    }

    /** 按鸟种下载时，在 A、B 级录音中优先选择背景干扰少的录音。 */
    fun downloadSpecies(bird: BirdName, onMissingKey: () -> Unit) {
        if (!canEditLibrary()) return
        if (settings.xenoApiKey.isBlank()) return onMissingKey()
        val aliasId = "species-${bird.sci}"
        if (isDownloading(aliasId)) return
        val request = scope.launch(start = CoroutineStart.LAZY) {
            val recording = try {
                AvailableBirds.lookup(bird, forDownload = true) ?: throw IllegalStateException("没有找到该鸟种可下载的录音")
            } catch (e: Exception) {
                ensureActive()
                toast("下载失败：${e.xenoQueryMessage()}")
                return@launch
            } finally {
                speciesQueries.finish(aliasId, coroutineContext.job)
            }
            downloadNow(recording, aliasId)
        }
        speciesQueries.start(aliasId, request)
    }

    fun download(sound: BirdSound) {
        if (!canEditLibrary()) return
        if (sound.id in downloads) return
        scope.launch { downloadNow(sound, null) }
    }

    /**
     * 流式下载 → 转码放大 → 加进音库（进随机抽取池）。进度同时驱动 App 内的进度环和通知栏的 Live Update，
     * 通知每变 2% 或每 400ms 才更新一次，否则一次下载会刷成百上千条。
     */
    internal suspend fun downloadNow(sound: BirdSound, aliasId: String?) {
        val url = sound.url ?: return
        if (sound.id in downloads || library.any { it.id == "${sound.id}-local" && !it.localMissing }) return
        val ids = setOfNotNull(sound.id, aliasId)
        downloads = downloads + ids.associateWith { null }
        try {
            downloadLock.withLock { saveRecording(sound, url, ids) }
        } finally {
            downloads = downloads - ids
        }
    }

    private suspend fun saveRecording(sound: BirdSound, url: String, ids: Set<String>) {
        fun progress(value: Float?) {
            downloads = downloads + ids.associateWith { value }
        }
        val title = "正在下载“${sound.cnName}”"
        // 批量下载由 BirdDownloadService 统一显示进度
        val notifier = if (sound.sciName in AvailableBirds.queued) null else DownloadNotifier(app)
        notifier?.update(title, "正在接收鸟鸣音频", -1)
        val refresh = scope.launch { notifier?.keepVisible() }
        var localFailure: String? = "无法创建临时文件，请检查设备存储空间"
        try {
            var lastPercent = -1
            var lastAt = 0L
            val downloaded = withContext(Dispatchers.IO) {
                withAudioSource(audioWorkspace.directory()) { raw ->
                    localFailure = null
                    Http.download(url, raw) { done, total ->
                        if (total <= 0) return@download
                        val percent = (done * 100 / total).toInt()
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (lastPercent < 0 || percent - lastPercent >= 2 || now - lastAt >= 400) {
                            lastPercent = percent
                            lastAt = now
                            scope.launch { progress(percent / 100f) }
                            notifier?.update(title, "$percent%", percent)
                        }
                    }
                    localFailure = "无法转码或保存录音，请检查文件格式和设备存储空间"
                    withContext(Dispatchers.Main) { progress(null) }
                    notifier?.update(title, "正在转码为闹钟音频…", -1)
                    val path = prepareRecording(raw, sound.id)
                    sound.copy(id = "${sound.id}-local", source = "${sound.source} · 已下载", url = null,
                        localPath = path, localBytes = File(path).length())
                }
            }
            // 音库里原来那条只能在线播放的，下完就被本机这条替换掉
            val saved = changeLibrary(File(checkNotNull(downloaded.localPath))) { current ->
                val previous = current.firstOrNull { it.id == downloaded.id || it.id == sound.id }
                val updated = downloaded.copy(credit = previous?.credit ?: downloaded.credit)
                current.filterNot { it.id == downloaded.id || it.id == sound.id } + updated
            }
            check(saved) { LIBRARY_WRITE_ERROR }
            if (previewing == sound.id) stopPreview()
            notifier?.finish("鸟鸣已下载", "“${sound.cnName}”已加入随机抽取池")
            if (notifier != null) toast("已下载“${sound.cnName}”")
        } catch (e: Exception) {
            val reason = e.audioMessage(localFailure)
            if (e is HttpStatusException && e.code in setOf(403, 404, 410)) AvailableBirds.invalidate(sound)
            notifier?.finish("鸟鸣下载失败", "${sound.cnName}：$reason")
            if (notifier != null) toast("下载失败：$reason")
        } finally {
            refresh.cancel()
        }
    }

    private fun Throwable.audioMessage(failure: String?): String = when {
        generateSequence(this) { it.cause }.any {
            it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC
        } -> "设备存储空间不足，请清理后重试"
        failure == null -> recordingDownloadMessage()
        this is SecurityException -> "没有读取权限，请重新选择文件"
        this is IOException || this is IllegalArgumentException -> failure
        else -> userMessage()
    }

    private fun validateAudio(source: File) {
        val probe = MediaPlayer()
        try {
            probe.setDataSource(source.path)
            probe.prepare()
            check(probe.trackInfo.any { it.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO }) { "所选文件没有音轨" }
            check(probe.duration > 0) { "音频没有可播放的内容" }
        } finally {
            probe.release()
        }
    }

    private fun publishAudio(source: File, destination: File): String {
        java.nio.file.Files.move(source.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        return destination.path
    }

    private fun prepareRecording(source: File, id: String): String {
        val target = File.createTempFile("recording-", ".m4a", source.parentFile)
        try {
            AudioTranscoder.transcode(source, target, 2.5f)
            val directory = soundsDir()
            val name = safeFileName(id)
            val destination = File(directory, "$name.m4a")
            // 原路径可能被目录或无法读取的旧文件占用。保留它，校验新录音后再切换音库记录。
            val file = if (destination.exists()) File(directory, "$name-${java.util.UUID.randomUUID()}.m4a") else destination
            validateAudio(target)
            return publishAudio(target, file)
        } finally {
            target.delete()
        }
    }

    private fun safeFileName(value: String) = value.replace(Regex("[^a-zA-Z0-9_.-]+"), "_")

    // ─────────────────────────── 试听 ───────────────────────────

    fun togglePreview(sound: BirdSound, fromSearch: Boolean = false) {
        if (ringingAsset != null) return
        if (previewing == sound.id) {
            stopPreview()
            return
        }
        stopPreview()
        val player = MediaPlayer()
        var prepared = false
        try {
            // 和响铃走同一个音量通道，试听多大声，闹钟就多大声
            player.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
            )
            player.isLooping = true
            when {
                sound.localPath != null -> player.setDataSource(sound.localPath)
                sound.assetPath != null -> app.assets.openFd(sound.assetPath).use { player.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
                !sound.url.isNullOrEmpty() -> player.setDataSource(sound.url)
                else -> throw IllegalStateException()
            }
            player.setOnPreparedListener {
                prepared = true
                if (preview === it) it.start()
            }
            player.setOnErrorListener { mp, what, extra ->
                if (preview === mp) {
                    stopPreview()
                    if (!prepared && what != MediaPlayer.MEDIA_ERROR_SERVER_DIED && extra != MediaPlayer.MEDIA_ERROR_TIMED_OUT) {
                        markFailedRecording(sound)
                    }
                    toast("无法播放这条鸟鸣")
                }
                true
            }
            preview = player
            previewFromSearch = fromSearch
            previewing = sound.id
            player.prepareAsync()
        } catch (e: Exception) {
            if (preview === player) stopPreview() else player.release()
            if (e is IOException) markFailedRecording(sound)
            toast("无法播放这条鸟鸣")
        }
    }

    fun stopSearchPreview() {
        if (previewFromSearch) stopPreview()
    }

    fun stopPreview() {
        preview?.release()
        preview = null
        previewFromSearch = false
        previewing = null
    }

    // ─────────────────────────── 每日一鸟的照片 ───────────────────────────

    /** 查照片 + 把图下到本地，两步都在 IO 线程。查到了图但下不下来也算失败（可重试）。 */
    fun loadPhoto(sci: String, forceRefresh: Boolean): Pair<PhotoResult, File?> {
        val result = BirdPhotos.lookup(sci, kv, { Http.get(it) }, forceRefresh)
        val file = result.photo?.let { BirdPhotos.imageFile(File(app.filesDir, "bird_photos"), sci, it, forceRefresh) }
        return if (result.status == PhotoStatus.Found && file == null) PhotoResult(PhotoStatus.Failed, result.photo) to null else result to file
    }
}
