package com.birdalarm.bird_alarm

import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.random.Random

/** 键值存储：生产用 SharedPreferences，单测用内存表。 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getLong(key: String): Long?
    fun putLong(key: String, value: Long)
    fun remove(key: String)
}

/** 闹钟的重复规则。[key] 是存档里的名字，和 Flutter 版一致。 */
enum class RepeatRule(val key: String, val label: String) {
    Weekdays("weekdays", "自定义"),
    ChinaWorkdays("chinaWorkdays", "工作日"),
    ClassSchedule("classSchedule", "课表"),
    ChinaHolidays("chinaHolidays", "节假日"),
}

data class BirdAlarm(
    val id: String,
    val time: LocalTime,
    /** 1 = 周一 … 7 = 周日。自定义规则下为空表示每天都响（Flutter 版就是这么算的）。 */
    val repeatDays: Set<Int>,
    val rule: RepeatRule,
    val enabled: Boolean,
    val label: String,
    /** 光闹钟比鸟鸣提前多少分钟开始亮（0~30），只在设置里打开「联动 HA 光闹钟」时生效。 */
    val lightLeadMinutes: Int = DEFAULT_LIGHT_LEAD,
    /** 「课表」规则下没有早八的工作日响这个时间；有早八那天响 [time]。其他规则不用它。 */
    val noEarlyTime: LocalTime = DEFAULT_NO_EARLY,
) {
    /** 这个闹钟在 [date] 那天几点响；那天不响返回 null。某天几点响统一走这里。 */
    fun timeOn(date: LocalDate): LocalTime? = when (rule) {
        RepeatRule.ClassSchedule -> when (scheduleDayOf(date)) {
            ScheduleDay.EarlyClass -> time
            ScheduleDay.Workday -> noEarlyTime
            ScheduleDay.Holiday -> null
        }
        RepeatRule.ChinaWorkdays -> time.takeIf { ChinaWorkdayCalendar.isWorkday(date) }
        // 休息日：法定节假日 + 正常放假的周末；调休补班日与普通工作日不响
        RepeatRule.ChinaHolidays -> time.takeIf { !ChinaWorkdayCalendar.isWorkday(date) }
        RepeatRule.Weekdays -> time.takeIf { repeatDays.isEmpty() || date.dayOfWeek.value in repeatDays }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("hour", time.hour)
        .put("minute", time.minute)
        .put("repeatDays", JSONArray(repeatDays.sorted()))
        .put("repeatRule", rule.key)
        .put("enabled", enabled)
        .put("label", label)
        .put("lightLeadMinutes", lightLeadMinutes)
        .put("noEarlyHour", noEarlyTime.hour)
        .put("noEarlyMinute", noEarlyTime.minute)

    companion object {
        const val DEFAULT_LIGHT_LEAD = 10
        const val DEFAULT_LABEL = "鸟鸣唤醒"
        val DEFAULT_NO_EARLY: LocalTime = LocalTime.of(8, 30)

        internal fun initial(activeId: String?, sources: JSONObject, now: Long): BirdAlarm {
            val id = activeId ?: sources.keys().asSequence().map { sources.getString(it) }
                .distinct().singleOrNull() ?: "${now * 1000}"
            return BirdAlarm(id, LocalTime.of(7, 30), setOf(1, 2, 3, 4, 5), RepeatRule.Weekdays, true, "工作日鸟鸣")
        }

        fun fromJson(json: JSONObject): BirdAlarm = BirdAlarm(
            id = json.recordId(),
            time = LocalTime.of(json.optInt("hour", 7), json.optInt("minute", 0)),
            repeatDays = parseRepeatDays(json),
            rule = parseRule(json),
            enabled = json.optBoolean("enabled", true),
            label = json.optString("label", "晨间鸟鸣"),
            lightLeadMinutes = json.optInt("lightLeadMinutes", DEFAULT_LIGHT_LEAD).coerceIn(0, 30),
            noEarlyTime = LocalTime.of(
                json.optInt("noEarlyHour", DEFAULT_NO_EARLY.hour),
                json.optInt("noEarlyMinute", DEFAULT_NO_EARLY.minute),
            ),
        )

        private fun parseRepeatDays(json: JSONObject): Set<Int> {
            if (!json.has("repeatDays")) return emptySet()
            val days = requireNotNull(json.optJSONArray("repeatDays")) { "重复星期应为数组" }
            return buildSet {
                for (index in 0 until days.length()) {
                    val day = days.get(index)
                    require(day is Int && day in 1..7) { "重复星期应为 1 到 7 的整数" }
                    add(day)
                }
            }
        }

        private fun parseRule(json: JSONObject): RepeatRule = when (json.optString("repeatRule")) {
            "chinaWorkdays" -> RepeatRule.ChinaWorkdays
            "chinaHolidays" -> RepeatRule.ChinaHolidays
            "classSchedule" -> RepeatRule.ClassSchedule
            // 只在没合并的 v1.6.0 测试包里出现过的两条规则，退回工作日：每个工作日照原时间响，宁早勿漏
            "earlyClass", "noEarlyClass" -> RepeatRule.ChinaWorkdays
            "weekdays" -> RepeatRule.Weekdays
            // 更早的存档只有 useChinaWorkdays 布尔字段
            else -> if (json.optBoolean("useChinaWorkdays", false)) RepeatRule.ChinaWorkdays else RepeatRule.Weekdays
        }

        fun listFromJson(raw: String): List<BirdAlarm> {
            val records = JSONArray(raw)
            val ids = HashSet<String>()
            return List(records.length()) { index ->
                val alarm = fromJson(records.getJSONObject(index))
                require(ids.add(alarm.id)) { "闹钟编号重复" }
                alarm
            }
        }
        fun listToJson(alarms: List<BirdAlarm>): String = JSONArray(alarms.map { it.toJson() }).toString()
    }
}

private fun JSONObject.recordId(): String {
    val value = get("id")
    require(value is String || value is Number) { "记录编号无效" }
    return value.toString().also { require(it.isNotBlank()) { "记录编号为空" } }
}

/** 一条鸟鸣。内置的有 [assetPath]，下载 / 导入的有 [localPath]，只加进音库没下载的只有 [url]。 */
data class BirdSound(
    val id: String,
    val cnName: String,
    val enName: String,
    val sciName: String,
    val source: String,
    val url: String? = null,
    val localPath: String? = null,
    val assetPath: String? = null,
    // 每次回到前台重新检查，文件可用性不写入备份。
    val localMissing: Boolean = false,
    val localBytes: Long? = null,
    val credit: RecordingCredit? = null,
) {
    val playable: Boolean get() = !localMissing && (!url.isNullOrEmpty() || localPath != null || assetPath != null)
    internal fun checkLocalFile(): BirdSound {
        val path = localPath ?: return this
        val missing = !readableRecording(path, localBytes)
        return if (missing == localMissing) this else copy(localMissing = missing)
    }
    val builtIn: Boolean get() = id.startsWith("starter-")

    /** 原生响铃引用它的路径：本机文件用绝对路径，内置的用 APK 里的 asset 路径。只能在线播放的不进抽取池。 */
    val nativeRef: String? get() = if (localMissing) null else localPath ?: assetPath

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("cnName", cnName).put("enName", enName).put("sciName", sciName).put("source", source)
        .apply {
            url?.let { put("url", it) }
            localPath?.let { put("localPath", it) }
            localBytes?.let { put("localBytes", it) }
            assetPath?.let { put("assetPath", it) }
            credit?.let { put("credit", it.toJson()) }
        }

    companion object {
        fun fromJson(json: JSONObject): BirdSound = fromJson(json, json.getString("id"))

        private fun fromJson(json: JSONObject, id: String): BirdSound = BirdSound(
            id = id,
            cnName = json.optStringOrNull("cnName") ?: json.optStringOrNull("enName") ?: "未知鸟种",
            enName = json.optString("enName"),
            sciName = json.optString("sciName"),
            source = json.optStringOrNull("source") ?: "本地",
            url = json.optStringOrNull("url"),
            localPath = json.optStringOrNull("localPath"),
            localBytes = json.optLong("localBytes").takeIf { it > 0 },
            assetPath = json.optStringOrNull("assetPath"),
            credit = if (json.isNull("credit")) null else RecordingCredit.fromJson(json.getJSONObject("credit")),
        )

        fun listFromJson(raw: String): List<BirdSound> = JSONArray(raw).let { a -> (0 until a.length()).map { fromJson(a.getJSONObject(it)) } }

        // 旧备份恢复时仍须逐条迁移文件路径。加载到界面或生成新备份前才检查自定义音库编号。
        internal fun savedLibrary(raw: String): List<BirdSound> {
            val records = JSONArray(raw)
            val ids = HashSet<String>()
            return List(records.length()) { index ->
                val record = records.getJSONObject(index)
                val id = record.recordId()
                require(ids.add(id)) { "录音编号重复" }
                val sound = fromJson(record, id)
                require(!sound.builtIn) { "录音编号与内置鸟鸣冲突" }
                sound
            }
        }
        fun listToJson(sounds: List<BirdSound>): String = JSONArray(sounds.map { it.toJson() }).toString()
    }
}

/** IOC / AviList 名录里的一种鸟。 */
data class BirdName(val sci: String, val display: String, val cn: String, val en: String) {
    fun matchesExactly(query: String): Boolean =
        display.equals(query, true) || cn.equals(query, true) || en.equals(query, true) || sci.equals(query, true)

    fun matches(query: String): Boolean =
        display.contains(query, true) || cn.contains(query, true) || en.contains(query, true) || sci.contains(query, true)
}

internal fun alternateNames(title: String, english: String, scientific: String): List<String> =
    listOf(english.trim(), scientific.trim())
        .filter { it.isNotEmpty() && !it.equals(title.trim(), ignoreCase = true) }
        .distinctBy { it.lowercase() }

/** 按完整音库排序，搜索或文件暂时不可读时仍能认出同一条录音。 */
internal fun recordingOrdinals(library: List<BirdSound>): Map<String, Int> = buildMap {
    for (group in library.groupBy { it.cnName.trim().lowercase() }.values) {
        if (group.size > 1) group.forEachIndexed { index, sound -> put(sound.id, index + 1) }
    }
}

internal fun searchRecordings(query: String, library: List<BirdSound>): Pair<List<BirdSound>, List<BirdSound>> {
    val term = query.trim()
    if (term.isEmpty()) return emptyList<BirdSound>() to library
    val (matching, other) = library.partition {
        it.cnName.contains(term, true) || it.enName.contains(term, true) || it.sciName.contains(term, true)
    }
    return matching.sortedByDescending {
        it.cnName.equals(term, true) || it.enName.equals(term, true) || it.sciName.equals(term, true)
    } to other
}

internal fun filterNames(query: String, catalog: List<BirdName>, shownSpecies: Set<String> = emptySet()): List<BirdName> {
    val term = query.trim()
    if (term.isEmpty()) return emptyList()
    val limit = 30
    val exact = mutableListOf<BirdName>()
    val partial = mutableListOf<BirdName>()
    for (bird in catalog) {
        if (bird.sci in shownSpecies) continue
        if (bird.matchesExactly(term)) {
            exact += bird
            if (exact.size == limit) return exact
        } else if (partial.size < limit && bird.matches(term)) {
            partial += bird
        }
    }
    return exact + partial.take(limit - exact.size)
}

/** 缺这个键或值是 null 时返回 null（optString 会返回空串或 "null"）。 */
fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else optString(key)

// ─────────────────────────── 排程：纯函数，原生和界面共用一套 ───────────────────────────

/**
 * 某个闹钟在 (from, from+366 天) 内的下一次响铃；找不到返回 null。
 * 窗口取一年：「节假日」这类规则相邻两次可能隔好几天（旧的 8 天窗口会让闹钟被静默取消）。
 * [skip] 保存每个跳过时刻对应的闹钟 ID，空集合表示旧版按整个时刻跳过。
 */
fun BirdAlarm.nextOccurrence(
    from: LocalDateTime, skip: Map<Long, Set<String>> = emptyMap(),
    zone: ZoneId = ZoneId.systemDefault(), afterMillis: Long = from.epochMillis(zone),
): LocalDateTime? {
    for (offset in 0L until 366L) {
        val day = from.toLocalDate().plusDays(offset)
        // 春季不存在的时间顺延，秋季重复的时间只取第一次。
        val at = day.atTime(timeOn(day) ?: continue).atZone(zone)
        val millis = at.toInstant().toEpochMilli()
        if (millis <= afterMillis) continue
        val ids = skip[millis]
        if (ids != null && (ids.isEmpty() || id in ids)) continue
        return at.toLocalDateTime()
    }
    return null
}

/** 已到点的广播可能还在主线程队列中，后台重排应等待接收器消费。 */
fun awaitingDelivery(first: Long?, now: Long): Boolean = first != null && first > 0 && now - first in 0L..60_000L

internal fun keepsOccurrence(
    previous: BirdAlarm, current: BirdAlarm?, at: Long, zone: ZoneId = ZoneId.systemDefault(),
): Boolean {
    if (current == null || !current.enabled) return false
    val day = millisToLocal(at, zone).toLocalDate()
    fun matches(time: LocalTime) = day.atTime(time).epochMillis(zone) == at
    val splitClassTimes = current.rule == RepeatRule.ClassSchedule &&
        matches(previous.time) && matches(previous.noEarlyTime) && current.time != current.noEarlyTime
    if (current.rule != previous.rule || splitClassTimes ||
        (current.rule == RepeatRule.Weekdays && current.repeatDays != previous.repeatDays)) {
        return current.timeOn(day)?.let(::matches) == true
    }
    // 课表在读取中时，按原排程使用的时间判断用户有没有改动这一轮。
    return (matches(previous.time) && matches(current.time)) ||
        (current.rule == RepeatRule.ClassSchedule && matches(previous.noEarlyTime) && matches(current.noEarlyTime))
}

/** 广播正在送达时，仅保留原来就属于本轮的来源。新建的同刻闹钟从下一次开始。 */
internal fun regularQueue(
    alarms: List<BirdAlarm>, now: Long, skip: Map<Long, Set<String>>,
    pending: Long?, sources: Set<String>, zone: ZoneId = ZoneId.systemDefault(),
): Map<Long, Set<String>> {
    val times = linkedMapOf<Long, Set<String>>()
    if (pending != null) {
        val byId = alarms.associateBy { it.id }
        val retained = sources.filterTo(linkedSetOf()) { id ->
            val alarm = byId[id] ?: return@filterTo false
            keepsOccurrence(alarm, alarm, pending, zone)
        }
        if (retained.isNotEmpty()) times[pending] = retained
    }
    val future = upcomingGroups(alarms, millisToLocal(now, zone), skip, 8 - times.size, zone, now)
    for ((time, group) in future) times[time.epochMillis(zone)] = group.mapTo(linkedSetOf()) { it.id }
    return times
}

/** 已到点但尚未收到响铃广播时，用户仍可取消当前这一轮。 */
internal fun matchesPendingAlarm(at: Long, expected: Long): Boolean = at > 0 && at == expected

fun matchesAlarm(at: Long, expected: Long, now: Long, countdown: Boolean): Boolean =
    matchesPendingAlarm(at, expected) && (if (countdown) at > now else at <= now)

// 广播已通过来源校验。续排会移除所有到点的时刻，贪睡先送达时也要保留正式闹钟的来源。
internal fun regularTriggerForRing(snooze: Boolean, regularAt: Long, now: Long): Long? =
    regularAt.takeIf { !snooze || it in 1L..now }

internal fun remainingTriggers(queue: List<Long>, throughMillis: Long): List<Long> =
    queue.dropWhile { it <= throughMillis }

// 旧版贪睡也使用正式闹钟的查看入口。核对正式闹钟时还需排除同刻的旧贪睡。
internal fun keepRegisteredAlarm(target: Long, now: Long, registered: Long?, sameIntent: Boolean, snooze: Long = 0L): Boolean =
    target > now && registered == target && sameIntent && snooze != target

/** 所有启用的闹钟里最早的一次（严格晚于 [after]）。 */
fun nextEnabledOccurrence(
    alarms: List<BirdAlarm>, after: LocalDateTime, skip: Map<Long, Set<String>> = emptyMap(),
    zone: ZoneId = ZoneId.systemDefault(), afterMillis: Long = after.epochMillis(zone),
): Pair<LocalDateTime, BirdAlarm>? =
    alarms.asSequence().filter { it.enabled }
        .mapNotNull { a -> a.nextOccurrence(after, skip, zone, afterMillis)?.let { it to a } }
        .minByOrNull { it.first }

/**
 * 接下来若干次（跨所有启用的闹钟）的响铃，升序。下发给原生：每次响铃后 / 在通知里关掉后，
 * 原生据此续排下一次，不用打开 App。
 */
fun upcomingOccurrences(
    alarms: List<BirdAlarm>, now: LocalDateTime, skip: Map<Long, Set<String>> = emptyMap(),
    count: Int = 8, zone: ZoneId = ZoneId.systemDefault(), nowMillis: Long = now.epochMillis(zone),
): List<Pair<LocalDateTime, BirdAlarm>> =
    upcomingGroups(alarms, now, skip, count, zone, nowMillis).map { (time, group) -> time to group.first() }

internal fun upcomingGroups(
    alarms: List<BirdAlarm>, now: LocalDateTime, skip: Map<Long, Set<String>> = emptyMap(),
    count: Int = 8, zone: ZoneId = ZoneId.systemDefault(), nowMillis: Long = now.epochMillis(zone),
): List<Pair<LocalDateTime, List<BirdAlarm>>> {
    if (count <= 0) return emptyList()
    val enabled = alarms.filter { it.enabled }
    val candidates = enabled.map { it.nextOccurrence(now, skip, zone, nowMillis) }.toMutableList()
    val result = ArrayList<Pair<LocalDateTime, List<BirdAlarm>>>()
    while (result.size < count) {
        val next = candidates.minWithOrNull(nullsLast<LocalDateTime>()) ?: break
        // 同一时刻只响一次，保留全部来源供通知跳过，首项仍用于标签和贪睡。
        val group = mutableListOf<BirdAlarm>()
        val after = next.epochMillis(zone)
        for (i in candidates.indices) {
            if (candidates[i] != next) continue
            group += enabled[i]
            if (result.size + 1 < count) candidates[i] = enabled[i].nextOccurrence(next, skip, zone, after)
        }
        result += next to group
    }
    return result
}

private fun mergeTriggerIds(prior: Set<String>?, ids: Set<String>): Set<String> =
    when {
        prior == null -> ids
        prior.isEmpty() || ids.isEmpty() -> emptySet()
        else -> prior + ids
    }

internal fun <T> skipGroup(previous: Map<T, Set<String>>, at: T, ids: Set<String>): Map<T, Set<String>> =
    previous + (at to mergeTriggerIds(previous[at], ids))

// 合并后的实际时刻无法反推跳时前的设定时间，另存本地日期和时间。
internal typealias LocalGroups = Map<LocalDateTime, Set<String>>

internal data class ZoneQueue(val active: LocalGroups, val deferred: LocalGroups)

/** 首次解锁前无法从闹钟设置重算。保留因换区暂时过期的时刻，已响过和已跳过的来源由当前队列剔除。 */
internal fun queueAfterZoneChange(
    local: LocalGroups, queue: Map<Long, Set<String>>, deferred: LocalGroups,
    previous: ZoneId, zone: ZoneId, now: Long,
): ZoneQueue {
    val active = linkedMapOf<LocalDateTime, Set<String>>()
    val later = linkedMapOf<LocalDateTime, Set<String>>()
    for ((time, ids) in deferred + local.retainSources(queue, previous)) {
        val at = time.epochMillis(zone)
        if (at > now || awaitingDelivery(at, now)) active[time] = ids
        else if (time.epochMillis(ZoneOffset.MIN) > now) later[time] = ids
    }
    return ZoneQueue(active, later)
}

// 向东切换时本地时间可能已过，切回后仍应跳过。仅在所有合法时区都已过期时丢弃。
internal fun LocalGroups.retainSkips(now: Long): LocalGroups =
    filterKeys { it.epochMillis(ZoneOffset.MIN) > now }

internal fun localGroups(groups: Map<Long, Set<String>>, alarms: List<BirdAlarm>, zone: ZoneId): LocalGroups {
    val byId = alarms.associateBy { it.id }
    val result = mutableMapOf<LocalDateTime, MutableSet<String>>()
    for ((at, ids) in groups) {
        val actual = millisToLocal(at, zone)
        val day = actual.toLocalDate()
        for (id in ids) {
            val local = byId[id]?.timeOn(day)?.let(day::atTime)?.takeIf { it.epochMillis(zone) == at } ?: actual
            result.getOrPut(local) { linkedSetOf() } += id
        }
    }
    return result
}

internal fun LocalGroups.retainSources(groups: Map<Long, Set<String>>, zone: ZoneId): LocalGroups {
    val result = mutableMapOf<LocalDateTime, Set<String>>()
    val saved = entries.groupBy { it.key.epochMillis(zone) }
    for ((at, ids) in groups) {
        val originals = saved[at].orEmpty()
        if (originals.isEmpty()) {
            result[millisToLocal(at, zone)] = ids
            continue
        }
        for ((local, sources) in originals) {
            if (ids.isEmpty()) result[local] = sources
            else (ids intersect sources).takeIf { it.isNotEmpty() }?.let { result[local] = it }
        }
    }
    return result
}

internal fun LocalGroups.inZone(zone: ZoneId): Map<Long, Set<String>> {
    val result = sortedMapOf<Long, Set<String>>()
    for ((local, ids) in toSortedMap()) {
        val at = local.epochMillis(zone)
        result[at] = mergeTriggerIds(result[at], ids)
    }
    return result
}

internal fun encodeTriggerIds(groups: Map<Long, Set<String>>): String = JSONObject().apply {
    for ((time, ids) in groups) put(time.toString(), JSONArray(ids.toList()))
}.toString()

internal fun decodeTriggerIds(raw: String): Map<Long, Set<String>> = decodeGroups(raw, String::toLong)

internal fun encodeLocalGroups(times: LocalGroups): String = JSONObject(times.mapKeys { it.key.toString() }).toString()

internal fun decodeLocalGroups(raw: String): LocalGroups = decodeGroups(raw) { LocalDateTime.parse(it) }

private fun <T> decodeGroups(raw: String, parse: (String) -> T): Map<T, Set<String>> {
    val json = JSONObject(raw)
    return json.keys().asSequence().associate { key ->
        val ids = json.getJSONArray(key)
        parse(key) to (0 until ids.length()).mapTo(linkedSetOf()) { ids.getString(it) }
    }
}

/** 刚刚（12 小时内）响过的那个闹钟：响铃页拿它显示标签。贪睡后再响时它还是原来那个。 */
fun lastOccurrence(alarms: List<BirdAlarm>, now: LocalDateTime): BirdAlarm? =
    alarms.filter { it.enabled }
        .mapNotNull { a ->
            (0L..1L).map { now.toLocalDate().minusDays(it) }
                .mapNotNull { d -> a.timeOn(d)?.let { d.atTime(it) } }
                .filter { !it.isAfter(now) && Duration.between(it, now).toHours() < 12 }
                .maxOrNull()?.let { it to a }
        }
        .maxByOrNull { it.first }?.second

/** 每次响铃对应的光闹钟开始亮的时刻：响铃时间减去该闹钟的提前量，去重、升序。 */
fun lightStartTimes(occurrences: List<Pair<LocalDateTime, BirdAlarm>>, zone: ZoneId = ZoneId.systemDefault()): List<Long> =
    occurrences.map { (at, alarm) -> at.epochMillis(zone) - alarm.lightLeadMinutes * 60_000L }.distinct().sorted()

internal fun upcomingLightTimes(
    alarms: List<BirdAlarm>, skip: Map<Long, Set<String>>, told: List<Long>, now: Long,
): List<Long> {
    val groups = upcomingGroups(alarms, millisToLocal(now), skip, nowMillis = now)
    val active = validLightTimes(emptyList(), told, now)
    val starts = groups.mapNotNull { (time, group) ->
        val options = lightStartTimes(group.map { time to it })
        if (options.any { it in active }) null else options.firstOrNull { it > now }
    }
    return active + starts.distinct().sorted()
}

/**
 * 推给光闹钟的亮灯时刻：还没到的几次，外加正在亮的那一次。正在亮的从 [told]（上次告诉灯的时刻）里找，
 * 闹钟响过、被跳过或删掉之后也认得出来。少了它，HA 会立刻把灯改成下一次的时间、打断日出。
 */
fun lightTimes(upcoming: List<Pair<LocalDateTime, BirdAlarm>>, told: List<Long>, now: Long): List<Long> =
    validLightTimes(lightStartTimes(upcoming), told, now)

internal fun validLightTimes(candidates: List<Long>, told: List<Long>, now: Long): List<Long> =
    told.filter { it <= now && it > now - LIGHT_GLOW_MINUTES * 60_000L } + candidates.filter { it > now }

/** 「7 小时 3 分钟」这样的剩余时间；没有下一次或已过返回 null。只在 App 内显示，不进常驻通知。 */
fun countdownText(now: LocalDateTime, target: LocalDateTime?): String? {
    if (target == null || target.isBefore(now)) return null
    return countdownText(Duration.between(now, target))
}

private fun countdownText(d: Duration): String {
    val days = d.toDays()
    val hours = d.toHours() % 24
    val minutes = d.toMinutes() % 60
    return when {
        days > 0 -> if (hours > 0) "$days 天 $hours 小时" else "$days 天"
        d.toHours() > 0 -> if (minutes > 0) "${d.toHours()} 小时 $minutes 分钟" else "${d.toHours()} 小时"
        d.toMinutes() > 0 -> "$minutes 分钟"
        else -> "不到 1 分钟"
    }
}

/** 文案向下取整，越过当前单位的边界才会变化。贪睡可从任意一秒开始。 */
internal fun countdownRefreshMillis(remaining: Duration): Long {
    val millis = remaining.toMillis()
    if (millis < 60_000L) return millis.coerceAtLeast(1L)
    val unit = if (remaining.toDays() > 0) 3_600_000L else 60_000L
    return millis % unit + 1L
}

/** 闹钟页大标题下那行状态（DESIGN §14：将来的时间写“距离下次响铃还有 7 小时 3 分钟”）。 */
fun nextRingStatus(now: LocalDateTime, next: LocalDateTime?): String =
    nextRingStatus(next?.let { Duration.between(now, it) })

fun nextRingStatus(remaining: Duration?): String = when {
    remaining == null || remaining.isNegative -> "暂无启用的闹钟"
    remaining.toMinutes() == 0L -> "距离下次响铃${countdownText(remaining)}"
    else -> "距离下次响铃还有 ${countdownText(remaining)}"
}

private val weekdayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

fun weekdayShort(day: Int): String = weekdayNames[day - 1].substring(1)

/** 闹钟卡片元信息里的重复规则。 */
fun repeatText(alarm: BirdAlarm): String = when (alarm.rule) {
    RepeatRule.ChinaWorkdays -> "工作日"
    RepeatRule.ChinaHolidays -> "节假日"
    RepeatRule.ClassSchedule -> "课表"
    RepeatRule.Weekdays -> weekdaysText(alarm.repeatDays)
}

fun weekdaysText(days: Set<Int>): String = when {
    days.isEmpty() || days.size == 7 -> "每天"
    days == setOf(1, 2, 3, 4, 5) -> "周一至周五"
    days == setOf(6, 7) -> "周末"
    else -> days.sorted().joinToString(" ") { weekdayNames[it - 1] }
}

fun LocalTime.hhmm(): String = "%02d:%02d".format(hour, minute)

/** 「今天 07:30」「明天 06:50」「9月28日 07:00」。 */
fun shortDateTime(t: LocalDateTime, today: LocalDate = LocalDate.now()): String {
    val day = when (t.toLocalDate()) {
        today -> "今天"
        today.plusDays(1) -> "明天"
        today.plusDays(2) -> "后天"
        else -> "${t.monthValue}月${t.dayOfMonth}日"
    }
    return "$day ${t.toLocalTime().hhmm()}"
}

fun LocalDateTime.epochMillis(zone: ZoneId = ZoneId.systemDefault()): Long = atZone(zone).toInstant().toEpochMilli()

fun millisToLocal(ms: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDateTime =
    java.time.Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime()

// ─────────────────────────── 每日一鸟 ───────────────────────────

/**
 * 按日期定随机种子挑「每日一鸟」：同一天永远是同一只，隔天自动换。
 * 只挑有中文名的鸟种；名录还没加载完（为空）时返回 null。
 */
fun pickDailyBird(names: List<BirdName>, day: LocalDate): BirdName? {
    val named = names.filter { it.cn.isNotEmpty() }
    if (named.isEmpty()) return null
    return named[Random(day.year * 10000 + day.monthValue * 100 + day.dayOfMonth).nextInt(named.size)]
}
