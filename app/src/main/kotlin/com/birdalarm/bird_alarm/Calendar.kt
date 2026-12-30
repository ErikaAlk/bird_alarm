package com.birdalarm.bird_alarm

import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 课表规则下的三种日子。 */
enum class ScheduleDay { EarlyClass, Workday, Holiday }

/**
 * 早八（第一节课 9 点前开始，兰大第一节 8:30）/ 无早八的工作日 / 节假日。
 * 工作日按 [ChinaWorkdayCalendar]（含调休）；课表来自 Cadence，放假调休它已经按校历算过。
 * 课表里没有这天的数据（没装 Cadence、没授权、超出读取范围）时，工作日一律按早八算：
 * 宁可早响，也不能让「无早八」的闹钟睡过第一节课。
 */
fun scheduleDayOf(date: LocalDate): ScheduleDay {
    val first = CadenceSchedule.firstClassMinute(date)
    if (first != null && first >= 0 && first < 9 * 60) return ScheduleDay.EarlyClass
    if (!ChinaWorkdayCalendar.isWorkday(date)) return ScheduleDay.Holiday
    return if (first == null) ScheduleDay.EarlyClass else ScheduleDay.Workday
}

/** 按日期合并两次查询。查询成功的空列表表示没课，失败时只沿用同一时区、同一天的记录。 */
internal fun scheduleWeek(
    first: LocalDate, starts: List<Long>?, zone: ZoneId, saved: Map<String, *>,
): Map<LocalDate, Int> {
    val dates = (0L..6L).map(first::plusDays)
    if (starts == null) {
        if (saved["zone"] != zone.id) return emptyMap()
        return dates.mapNotNull { date ->
            (saved[date.toString()] as? Int)?.takeIf { it in -1..1439 }?.let { date to it }
        }.toMap()
    }
    return firstClasses(first, 7, starts, zone)
}

private fun firstClasses(first: LocalDate, days: Int, starts: List<Long>, zone: ZoneId): Map<LocalDate, Int> {
    val next = (0 until days).associateTo(HashMap()) { first.plusDays(it.toLong()) to -1 }
    for (ms in starts) {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        val current = next[t.toLocalDate()] ?: continue
        val minute = t.hour * 60 + t.minute
        if (current < 0 || minute < current) next[t.toLocalDate()] = minute
    }
    return next
}

object CadenceSchedule {
    // 日期 → 第一节课开始的分钟数（0 点起算），-1 = 那天没课；不在表里 = 不知道。
    @Volatile private var firstClass: Map<LocalDate, Int> = emptyMap()

    fun firstClassMinute(date: LocalDate): Int? = firstClass[date]

    /**
     * 用 [firstDay] 起 [days] 天里所有课的开始时刻（毫秒）整体替换缓存；[starts] 为 null
     * 表示读不到，这些天都当「不知道」。有变化返回 true。
     */
    fun update(firstDay: LocalDate, days: Int, starts: List<Long>?, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        return replace(firstClasses(firstDay, if (starts == null) 0 else days, starts.orEmpty(), zone))
    }

    internal fun replace(next: Map<LocalDate, Int>): Boolean {
        val changed = next != firstClass
        firstClass = next
        return changed
    }
}

/**
 * 中国节假日数据：在线获取（timor.tech），带本地缓存；离线/失败时回退到
 * [ChinaWorkdayCalendar] 内置的 2026 表。数据为 日期 → 是否放假。
 */
object ChinaHolidayData {
    const val DATA_PREFIX = "holiday_cn_data_"
    const val FETCHED_PREFIX = "holiday_cn_fetched_"
    private const val REFRESH_MILLIS = 7 * 86_400_000L
    @Volatile private var offDays: Map<LocalDate, Boolean> = emptyMap()

    /** 某日是否放假：true=放假，false=调休补班，null=无在线数据。 */
    fun lookup(date: LocalDate): Boolean? = offDays[date]

    /** 解析 timor.tech 的返回并合并进内存；解析到有效数据返回 true。 */
    @Synchronized
    fun merge(body: String, expectedYear: Int? = null): Boolean = try {
        val response = JSONObject(body)
        require(response.optInt("code", 0) == 0)
        val holiday = response.getJSONObject("holiday")
        val parsed = HashMap<LocalDate, Boolean>()
        for (key in holiday.keys()) {
            val day = holiday.getJSONObject(key)
            val date = LocalDate.parse(day.getString("date"))
            require(date !in parsed)
            parsed[date] = when (day.get("holiday").toString().lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> error("无效的放假标记")
            }
        }
        val year = expectedYear ?: parsed.keys.first().year
        require(parsed.isNotEmpty() && parsed.keys.all { it.year == year })
        offDays = offDays.filterKeys { it.year != year } + parsed
        true
    } catch (_: Exception) {
        false
    }

    /** 用本地缓存填充内存数据（快速、无网络）。 */
    @Synchronized
    fun loadCache(store: KeyValueStore, today: LocalDate = LocalDate.now()): Boolean {
        var changed = false
        for (year in today.year..today.year + 1) {
            if (offDays.keys.any { it.year == year }) continue
            val body = store.getString("$DATA_PREFIX$year") ?: continue
            if (merge(body, year)) changed = true else store.remove("$FETCHED_PREFIX$year")
        }
        return changed
    }

    /** 后台刷新当年与次年的数据，一周内刷过就跳过；有更新返回 true（调用方据此重排闹钟）。 */
    fun refresh(store: KeyValueStore, fetch: (String) -> String, now: Long = System.currentTimeMillis()): Boolean {
        val today = millisToLocal(now).toLocalDate()
        var changed = loadCache(store, today)
        val year = today.year
        for (y in listOf(year, year + 1)) {
            val fetchedAt = store.getLong("$FETCHED_PREFIX$y") ?: 0L
            if (store.getString("$DATA_PREFIX$y") != null && holidayCacheFresh(fetchedAt, now)) continue
            try {
                val body = fetch("https://timor.tech/api/holiday/year/$y")
                val previous = offDays
                if (merge(body, y)) {
                    store.putString("$DATA_PREFIX$y", body)
                    store.putLong("$FETCHED_PREFIX$y", now)
                    if (previous != offDays) changed = true
                }
            } catch (_: Exception) {
                // 离线 / 失败：继续用缓存或内置 2026 表
            }
        }
        return changed
    }

    internal fun holidayCacheFresh(fetchedAt: Long, now: Long): Boolean =
        fetchedAt > 0 && now - fetchedAt in 0 until REFRESH_MILLIS
}

object ChinaWorkdayCalendar {
    private val holidays2026 = listOf(
        "2026-01-01", "2026-01-02", "2026-01-03",
        "2026-02-15", "2026-02-16", "2026-02-17", "2026-02-18", "2026-02-19", "2026-02-20", "2026-02-21", "2026-02-22", "2026-02-23",
        "2026-04-04", "2026-04-05", "2026-04-06",
        "2026-05-01", "2026-05-02", "2026-05-03", "2026-05-04", "2026-05-05",
        "2026-06-19", "2026-06-20", "2026-06-21",
        "2026-09-25", "2026-09-26", "2026-09-27",
        "2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04", "2026-10-05", "2026-10-06", "2026-10-07",
    ).map(LocalDate::parse).toSet()

    private val adjustedWorkdays2026 = listOf(
        "2026-01-04", "2026-02-14", "2026-02-28", "2026-05-09", "2026-09-20", "2026-10-10",
    ).map(LocalDate::parse).toSet()

    fun isWorkday(date: LocalDate): Boolean {
        offDayOverride(date)?.let { return !it }
        return date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY
    }

    // 该日期是否放假：true=放假，false=调休补班，null=普通日（按周一~周五判断）。
    // 优先用在线节假日数据，无则回退到内置 2026 表。
    private fun offDayOverride(date: LocalDate): Boolean? = ChinaHolidayData.lookup(date)
        ?: when (date) {
            in adjustedWorkdays2026 -> false
            in holidays2026 -> true
            else -> null
        }
}
