package com.birdalarm.bird_alarm

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** 早八 / 无早八 / 节假日的判定、「课表」闹钟、排程与光闹钟时刻。 */
class ScheduleTest {
    @Test
    fun `重复星期允许旧存档缺省和空数组并拒绝类型错误及越界`() {
        fun read(days: String) = BirdAlarm.listFromJson("""[{"id":"a","repeatDays":$days}]""").single()
        assertTrue(BirdAlarm.fromJson(JSONObject("""{"id":"a"}""")).repeatDays.isEmpty())
        assertTrue(read("[]").repeatDays.isEmpty())
        assertEquals(setOf(1, 7), read("[7,1,7]").repeatDays)
        for (invalid in listOf("null", "\"1,3\"", "[0]", "[1,8]", "[-1]", "[1.5]", "[\"1\"]", "[null]")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { read(invalid) }
        }
    }

    @Test
    fun `闹钟编号保留旧数字并拒绝空值和重复值`() {
        assertEquals(listOf("123", "abc"), BirdAlarm.listFromJson("""[{"id":123},{"id":"abc"}]""").map { it.id })
        for (raw in listOf("""[{"id":123},{"id":"123"}]""", """[{"id":null}]""", """[{"id":" "}]""")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { BirdAlarm.listFromJson(raw) }
        }
    }

    @Test
    fun `节假日缓存缺失满七天或手机时间调早后需要刷新`() {
        val now = LocalDateTime.of(2026, 12, 27, 10, 0).epochMillis()
        val week = 7 * 86_400_000L
        assertFalse(ChinaHolidayData.holidayCacheFresh(0L, now))
        assertFalse(ChinaHolidayData.holidayCacheFresh(now + 1, now))
        assertTrue(ChinaHolidayData.holidayCacheFresh(now - week + 1, now))
        assertFalse(ChinaHolidayData.holidayCacheFresh(now - week, now))
    }

    @Test
    fun `两个课表时间原本相同时只按当天适用的时间判断用户改动`() {
        val original = alarm(RepeatRule.ClassSchedule).copy(noEarlyTime = LocalTime.of(7, 0))
        val moveEarly = original.copy(time = LocalTime.of(8, 0))
        val moveLate = original.copy(noEarlyTime = LocalTime.of(9, 0))
        val early = ms(9, 28, 7, 0)
        val late = ms(9, 29, 7, 0)
        CadenceSchedule.update(monday, 2, listOf(ms(9, 28, 8, 30)), zone)
        assertFalse(keepsOccurrence(original, moveEarly, early, zone))
        assertTrue(keepsOccurrence(original, moveLate, early, zone))
        assertTrue(keepsOccurrence(original, moveEarly, late, zone))
        assertFalse(keepsOccurrence(original, moveLate, late, zone))
    }

    @Test
    fun `到点后把工作日改成节假日立即取消工作日本轮`() {
        val at = ms(9, 28, 7, 0)
        val original = alarm(RepeatRule.ChinaWorkdays)
        assertFalse(keepsOccurrence(original, original.copy(rule = RepeatRule.ChinaHolidays), at, zone))
        assertFalse(keepsOccurrence(original, null, at, zone))
        assertFalse(keepsOccurrence(original, original.copy(enabled = false), at, zone))
        assertTrue(keepsOccurrence(original, original.copy(label = "早起"), at, zone))
        val course = alarm(RepeatRule.ClassSchedule)
        assertTrue(keepsOccurrence(course, course.copy(time = LocalTime.of(6, 0)), ms(9, 28, 8, 30), zone))
    }

    @Test
    fun `到点后课表读取失败仍保留已排好的无早八闹钟`() {
        val at = ms(9, 28, 8, 30)
        val course = alarm(RepeatRule.ClassSchedule)
        CadenceSchedule.update(monday, 0, null, zone)
        assertEquals(LocalTime.of(7, 0), course.timeOn(monday))
        val queue = regularQueue(listOf(course), at + 1000, emptyMap(), at, setOf("a"), zone)
        assertEquals(setOf("a"), queue[at])
        val moved = course.copy(noEarlyTime = LocalTime.of(9, 0))
        assertFalse(at in regularQueue(listOf(moved), at + 1000, emptyMap(), at, setOf("a"), zone))
    }

    @Test
    fun `等待广播时停用下一只闹钟会更新后续七次`() {
        val at = LocalDateTime.of(2026, 12, 27, 9, 58).epochMillis()
        val current = alarm(RepeatRule.Weekdays, LocalTime.of(9, 58))
        val disabled = alarm(RepeatRule.Weekdays, LocalTime.of(7, 30), enabled = false, id = "b")
        val queue = regularQueue(listOf(current, disabled), at + 450, emptyMap(), at, setOf("a"))
        assertEquals(at, queue.keys.first())
        assertEquals(8, queue.size)
        assertTrue(queue.values.all { it == setOf("a") })
    }

    @Test
    fun `等待广播时只保留同刻原来源并尊重原顺序`() {
        val at = LocalDateTime.of(2026, 12, 27, 7, 0).epochMillis()
        val a = alarm(RepeatRule.Weekdays)
        val changed = a.copy(id = "b", time = LocalTime.of(7, 1))
        val alarms = listOf(a, changed, a.copy(id = "c"), a.copy(id = "new"))
        val queue = regularQueue(alarms, at + 450, emptyMap(), at, linkedSetOf("deleted", "c", "a", "b"))
        assertEquals(listOf("c", "a"), queue.getValue(at).toList())
        assertEquals(setOf("b"), queue[at + 60_000])
        assertEquals(at + 60_000, regularQueue(listOf(changed), at + 450, emptyMap(), at, setOf("b")).keys.first())
        assertTrue(regularQueue(emptyList(), at + 450, emptyMap(), at, setOf("a")).isEmpty())
    }

    @Test
    fun `贪睡恢复只沿用尚未到点且查看入口匹配的登记`() {
        val at = 10_000L
        assertTrue(keepRegisteredAlarm(at, at - 3000, at, true))
        assertFalse(keepRegisteredAlarm(at, at - 3000, at, false))
        assertFalse(keepRegisteredAlarm(at, at - 3000, null, false))
        assertFalse(keepRegisteredAlarm(at, at, at, true))
    }

    @Test
    fun `只沿用系统确认仍在等待的同一条正式闹钟`() {
        val at = 10_000L
        assertTrue(keepRegisteredAlarm(at, at - 500, at, true, 0))
        assertFalse(keepRegisteredAlarm(at, at - 500, null, false, 0))
        assertFalse(keepRegisteredAlarm(at, at - 500, at, false, 0))
        assertFalse(keepRegisteredAlarm(at, at - 500, at, true, at))
        assertFalse(keepRegisteredAlarm(at, at - 500, at - 100, true, 0))
        assertFalse(keepRegisteredAlarm(at, at, at, true, 0))
    }

    @Test
    fun `同一时刻新建的闹钟不继承已删除闹钟的跳过记录`() {
        val now = LocalDateTime.of(2026, 9, 28, 6, 55)
        val at = now.plusMinutes(5)
        val original = alarm(RepeatRule.Weekdays, id = "original")
        val other = original.copy(id = "other")
        val added = original.copy(id = "added")
        val planned = upcomingGroups(listOf(original, other), now, count = 1).single()
        assertEquals(listOf(original, other), planned.second)
        val skipped = decodeTriggerIds(encodeTriggerIds(mapOf(at.epochMillis() to planned.second.map { it.id }.toSet())))
        assertEquals(at.plusDays(1), upcomingOccurrences(listOf(original, other), now, skipped, 1).single().first)
        assertEquals(at to added, upcomingOccurrences(listOf(added), now, skipped, 1).single())
        assertEquals(at to added, nextEnabledOccurrence(listOf(original, added), now, skipped))
        assertEquals(at to added, upcomingOccurrences(listOf(other, added), now, skipped, 1).single())
        val again = skipGroup(skipped, at.epochMillis(), setOf("added"))
        assertEquals(setOf("original", "other", "added"), again[at.epochMillis()])
        assertEquals(at.plusDays(1), nextEnabledOccurrence(listOf(other, added), now, again)?.first)
    }

    @Test
    fun `跳时合并多个跳过来源并保留旧版整次跳过`() {
        val berlin = ZoneId.of("Europe/Berlin")
        val fixed = ZoneId.of("+01:00")
        val early = LocalDate.of(2026, 3, 29).atTime(2, 30)
        val late = early.plusHours(1)
        val a = early.epochMillis(fixed)
        val b = late.epochMillis(fixed)
        val group = mapOf(b to setOf("b"), a to setOf("a"))
        val local = emptyMap<LocalDateTime, Set<String>>().retainSources(group, fixed)
        assertEquals(listOf("a", "b"), local.inZone(berlin).getValue(late.epochMillis(berlin)).toList())
        assertEquals(group, local.retainSources(local.inZone(berlin), berlin).inZone(fixed))
        assertEquals(setOf("b"), local.retainSources(mapOf(b to setOf("b")), fixed).inZone(berlin).values.single())
        for (legacy in listOf(early, late)) {
            val original = local + (legacy to emptySet())
            val merged = original.inZone(berlin)
            assertEquals(emptySet<String>(), merged.values.single())
            assertEquals(original.inZone(fixed), original.retainSources(merged, berlin).inZone(fixed))
        }
    }

    @Test
    fun `解锁前往返换区恢复暂时过期的闹钟并排除已消费来源`() {
        val west = ZoneId.of("Asia/Shanghai")
        val east = ZoneId.of("Asia/Tokyo")
        val time = LocalDate.of(2026, 12, 28).atTime(8, 0)
        val now = time.minusMinutes(30).epochMillis(west)
        val tomorrow = time.plusDays(1)
        val local = mapOf(time to setOf("a", "b"), tomorrow to setOf("a"), time.minusMinutes(10) to setOf("done"))
        val remaining = mapOf(time to setOf("b"), tomorrow to setOf("a"))
        val moved = queueAfterZoneChange(local, remaining.inZone(west), emptyMap(), west, east, now)
        assertEquals(mapOf(tomorrow to setOf("a")), moved.active)
        assertEquals(mapOf(time to setOf("b")), moved.deferred)
        val saved = decodeLocalGroups(encodeLocalGroups(moved.deferred))
        val back = queueAfterZoneChange(moved.active, moved.active.inZone(east), saved, east, west, now)
        assertEquals(remaining, back.active)
        assertTrue(back.deferred.isEmpty())
        val consumed = queueAfterZoneChange(back.active, emptyMap(), back.deferred, west, east, now)
        assertTrue(consumed.deferred.isEmpty())
        assertTrue(consumed.active.isEmpty())
        val expired = queueAfterZoneChange(emptyMap(), emptyMap(), saved, east, west, time.epochMillis(java.time.ZoneOffset.MIN))
        assertTrue(expired.deferred.isEmpty())
        assertTrue(expired.active.isEmpty())
    }

    @Test
    fun `在东京已过时的上海闹钟切回后仍跳过且在全部时区过期后清理`() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val tokyo = ZoneId.of("Asia/Tokyo")
        val time = LocalDate.of(2026, 12, 28).atTime(8, 0)
        val now = time.minusMinutes(5).epochMillis(shanghai)
        val saved = mapOf(time to setOf("morning"))
        val east = saved.inZone(tokyo)
        assertTrue(east.keys.single() < now)
        val retained = saved.retainSources(east, tokyo).retainSkips(now)
        assertEquals(saved.inZone(shanghai), retained.inZone(shanghai))
        assertTrue(retained.retainSkips(time.epochMillis(java.time.ZoneOffset.MIN)).isEmpty())
    }

    @Test
    fun `跳时当天跳过后切换到固定时区仍分别跳过两只闹钟`() {
        val berlin = ZoneId.of("Europe/Berlin")
        val fixed = ZoneId.of("+01:00")
        val day = LocalDate.of(2026, 3, 29)
        val alarms = listOf(2, 3).map { alarm(RepeatRule.Weekdays, LocalTime.of(it, 30), id = it.toString()) }
        val groups = mapOf(day.atTime(3, 30).epochMillis(berlin) to setOf("2", "3"))
        val local = decodeLocalGroups(encodeLocalGroups(localGroups(groups, alarms, berlin)))
        assertEquals(setOf("2"), local[day.atTime(2, 30)])
        val skipped = local.retainSources(groups, berlin).inZone(fixed)
        for (alarm in alarms) {
            val next = alarm.nextOccurrence(day.atTime(2, 25), skipped, fixed)
            assertEquals(day.plusDays(1).atTime(alarm.id.toInt(), 30), next)
        }
    }

    @Test
    fun `播放准备期间到点的正式闹钟仍须送达`() {
        val queue = listOf(999L, 1000L, 1001L)
        assertEquals(listOf(1000L, 1001L), remainingTriggers(queue, 999L))
        assertEquals(listOf(1001L), remainingTriggers(queue, 1000L))
        assertEquals(emptyList<Long>(), remainingTriggers(queue, 1001L))
    }

    @Test
    fun `默认闹钟沿用旧版贪睡或排程中的来源`() {
        val sources = org.json.JSONObject().put("1000", "a").put("2000", "a")
        assertEquals("a", BirdAlarm.initial(null, sources, 42L).id)
        assertEquals("b", BirdAlarm.initial("b", sources, 42L).id)
        val fresh = BirdAlarm.initial(null, org.json.JSONObject(), 42L)
        assertEquals("42000", fresh.id)
        assertEquals(fresh, BirdAlarm.listFromJson(BirdAlarm.listToJson(listOf(fresh))).single())
        assertEquals(emptyList<BirdAlarm>(), BirdAlarm.listFromJson("[]"))
    }

    @Test
    fun `贪睡与正式闹钟同时到期时广播顺序不改变来源`() {
        assertEquals(1000L, regularTriggerForRing(false, 1000L, 1000L))
        assertEquals(1000L, regularTriggerForRing(true, 1000L, 1000L))
        assertEquals(1000L, regularTriggerForRing(true, 1000L, 1100L))
        assertEquals(null, regularTriggerForRing(true, 1001L, 1000L))
        assertEquals(null, regularTriggerForRing(true, 0L, 1000L))
    }

    @Test
    fun `跨夏令时的日出按实际分钟数提前`() {
        val zone = ZoneId.of("Europe/Berlin")
        val ring = LocalDateTime.of(2026, 3, 29, 3, 10)
        val start = lightStartTimes(listOf(ring to alarm(RepeatRule.Weekdays, lead = 20)), zone).single()
        assertEquals(20 * 60_000L, ring.epochMillis(zone) - start)
        val autumn = LocalDateTime.of(2026, 10, 25, 3, 10)
        val second = lightStartTimes(listOf(autumn to alarm(RepeatRule.Weekdays, lead = 20)), zone).single()
        assertEquals(20 * 60_000L, autumn.epochMillis(zone) - second)
    }

    @Test
    fun `秋季时钟回拨后不再安排已经响过的时刻`() {
        val berlin = ZoneId.of("Europe/Berlin")
        val now = LocalDateTime.of(2026, 10, 25, 2, 10)
        val second = now.atZone(berlin).withLaterOffsetAtOverlap().toInstant().toEpochMilli()
        val alarm = alarm(RepeatRule.Weekdays, LocalTime.of(2, 30))
        assertEquals(now.plusDays(1).plusMinutes(20), alarm.nextOccurrence(now, zone = berlin, afterMillis = second))
    }

    @Test
    fun `春季跳时按实际响铃顺序排队并合并重复时刻`() {
        val berlin = ZoneId.of("Europe/Berlin")
        val day = LocalDate.of(2026, 3, 29)
        val alarms = listOf(2 to 30, 3 to 10, 3 to 30).map { (h, m) ->
            alarm(RepeatRule.Weekdays, LocalTime.of(h, m), id = "$h:$m")
        }
        val queue = upcomingOccurrences(alarms, day.atStartOfDay(), count = 3, zone = berlin)
        assertEquals(listOf(day.atTime(3, 10), day.atTime(3, 30), day.plusDays(1).atTime(2, 30)), queue.map { it.first })
        assertEquals("2:30", queue[1].second.id)
        assertEquals(day.plusDays(1).atTime(2, 30),
            upcomingOccurrences(alarms, day.atTime(3, 20), mapOf(day.atTime(3, 30).epochMillis(berlin) to emptySet()), 1, berlin).single().first)
    }

    @Test
    fun `后台补排保留刚到点的正式闹钟和贪睡`() {
        val now = ms(9, 28, 7, 0)
        assertTrue(awaitingDelivery(now, now))
        assertTrue(awaitingDelivery(now - 60_000, now))
        assertFalse(awaitingDelivery(now - 60_001, now))
        assertFalse(awaitingDelivery(now + 1, now))
        assertFalse(awaitingDelivery(null, now))
    }

    @Test
    fun `到点后仍可跳过等待投递的一轮且旧通知不能取消下一轮`() {
        val at = ms(9, 28, 7, 0)
        val now = at + 6_000L
        assertTrue(matchesAlarm(at, at, now, countdown = false))
        assertFalse(matchesAlarm(at, at, now, countdown = true))
        assertTrue(matchesPendingAlarm(at, at))
        assertFalse(matchesPendingAlarm(at, at + 60_000L))
        assertFalse(matchesPendingAlarm(at, 0L))
        assertFalse(matchesPendingAlarm(0L, 0L))
    }

    @Test
    fun `已续排时拒绝重复广播以及过期的通知操作`() {
        val first = ms(9, 28, 7, 0)
        val second = ms(9, 28, 7, 3)
        assertTrue(matchesAlarm(first, first, first, countdown = false))
        assertFalse(matchesAlarm(first, second, first + 1, countdown = false))
        assertFalse(matchesAlarm(second, second, first + 1, countdown = false))
        assertFalse(matchesAlarm(first, second, first - 1, countdown = true))
        assertFalse(matchesAlarm(first, first, first, countdown = true))
        assertTrue(matchesAlarm(second, second, first, countdown = true))
    }

    @Test
    fun `年度数据更新移除已撤销的调休并拒绝缺少放假标记的数据`() {
        val first = LocalDate.parse("2098-01-01")
        assertTrue(ChinaHolidayData.merge("""{"holiday":{"a":{"date":"2098-01-01","holiday":false}}}"""))
        assertFalse(ChinaHolidayData.merge("""{"holiday":{"a":{"date":"2098-01-01"}}}"""))
        assertTrue(ChinaHolidayData.merge("""{"holiday":{"b":{"date":"2098-01-02","holiday":true}}}"""))
        assertNull(ChinaHolidayData.lookup(first))
        assertEquals(true, ChinaHolidayData.lookup(first.plusDays(1)))
    }

    private val zone = ZoneId.of("Asia/Shanghai")

    // 2026-09-28 周一、09-29 周二、09-30 周三是普通工作日；10-03 是国庆假期
    private val monday = LocalDate.of(2026, 9, 28)

    private fun ms(month: Int, day: Int, hour: Int, minute: Int) = LocalDateTime.of(2026, month, day, hour, minute).epochMillis(zone)

    private fun alarm(rule: RepeatRule, time: LocalTime = LocalTime.of(7, 0), days: Set<Int> = emptySet(), lead: Int = 10, enabled: Boolean = true, id: String = "a") =
        BirdAlarm(id, time, days, rule, enabled, "", lead, LocalTime.of(8, 30))

    @After
    fun reset() {
        CadenceSchedule.update(monday, 0, null, zone)
    }

    @Test
    fun `跨夜复查读不到课表时保留无早八的响铃和日出时间`() {
        val day = LocalDate.of(2026, 12, 30)
        val previous = scheduleWeek(day.minusDays(1), listOf(ms(12, 30, 16, 30), ms(12, 31, 8, 30)), zone, emptyMap<String, Int>())
        val saved = previous.mapKeys { it.key.toString() } + ("zone" to zone.id)
        val restored = scheduleWeek(day, null, zone, saved)
        CadenceSchedule.replace(restored)
        val course = alarm(RepeatRule.ClassSchedule, LocalTime.of(7, 20), lead = 30).copy(noEarlyTime = LocalTime.of(8, 40))
        val queue = upcomingOccurrences(listOf(course), day.atStartOfDay(), count = 2, zone = zone)
        assertEquals(listOf(ms(12, 30, 8, 40), ms(12, 31, 7, 20)), queue.map { it.first.epochMillis(zone) })
        assertEquals(listOf(ms(12, 30, 8, 10), ms(12, 31, 6, 50)), lightStartTimes(queue, zone))
        assertEquals(-1, restored[day.plusDays(2)])
        assertNull(restored[day.plusDays(6)])
        assertTrue(scheduleWeek(day, null, ZoneId.of("UTC"), saved).isEmpty())
        assertEquals(-1, scheduleWeek(day, emptyList(), zone, saved)[day.plusDays(1)])
        assertEquals(510, scheduleWeek(day, listOf(ms(12, 30, 8, 30)), zone, saved)[day])
    }

    @Test
    fun `日出前复查避开已过时刻并保留更早的重试`() {
        val hour = Duration.ofHours(1)
        val times = listOf(-1000L, hour.toMillis())
        fun delay(minute: Long) = lightCheckDelay(times, Duration.ofMinutes(minute).toMillis(), hour)
        assertEquals(Duration.ofMinutes(45), delay(0))
        assertEquals(Duration.ofMinutes(11), delay(45))
        assertEquals(hour, delay(56))
        assertEquals(hour, delay(60))
        assertEquals(Duration.ofMinutes(2), lightCheckDelay(times, 0, Duration.ofMinutes(2)))
    }

    @Test
    fun `第一节 9 点前是早八，9 点整不是`() {
        CadenceSchedule.update(monday, 3, listOf(ms(9, 28, 10, 20), ms(9, 28, 8, 30), ms(9, 29, 9, 0)), zone)
        assertEquals(ScheduleDay.EarlyClass, scheduleDayOf(LocalDate.of(2026, 9, 28)))
        assertEquals(ScheduleDay.Workday, scheduleDayOf(LocalDate.of(2026, 9, 29)))
        // 读到了、那天没课的工作日：无早八
        assertEquals(ScheduleDay.Workday, scheduleDayOf(LocalDate.of(2026, 9, 30)))
    }

    @Test
    fun `读不到课表的工作日按早八算，休息日还是节假日`() {
        CadenceSchedule.update(monday, 3, null, zone)
        assertEquals(ScheduleDay.EarlyClass, scheduleDayOf(LocalDate.of(2026, 9, 29)))
        assertEquals(ScheduleDay.Holiday, scheduleDayOf(LocalDate.of(2026, 10, 3)))
        // 超出读取范围的工作日同样按早八
        CadenceSchedule.update(monday, 1, emptyList(), zone)
        assertEquals(ScheduleDay.Workday, scheduleDayOf(LocalDate.of(2026, 9, 28)))
        assertEquals(ScheduleDay.EarlyClass, scheduleDayOf(LocalDate.of(2026, 9, 29)))
    }

    @Test
    fun `课表没变时不报变化`() {
        val starts = listOf(ms(9, 28, 8, 30))
        CadenceSchedule.update(monday, 2, starts, zone)
        assertFalse(CadenceSchedule.update(monday, 2, starts, zone))
        assertTrue(CadenceSchedule.update(monday, 2, emptyList(), zone))
    }

    @Test
    fun `「课表」闹钟一个管两种工作日，休息日不响`() {
        val a = alarm(RepeatRule.ClassSchedule)
        CadenceSchedule.update(monday, 2, listOf(ms(9, 28, 8, 30), ms(9, 29, 10, 20)), zone)
        assertEquals(LocalTime.of(7, 0), a.timeOn(LocalDate.of(2026, 9, 28)))
        assertEquals(LocalTime.of(8, 30), a.timeOn(LocalDate.of(2026, 9, 29)))
        // 读取范围外的工作日：按早八
        assertEquals(LocalTime.of(7, 0), a.timeOn(LocalDate.of(2026, 9, 30)))
        assertNull(a.timeOn(LocalDate.of(2026, 10, 3)))
    }

    @Test
    fun `工作日和节假日规则按调休走`() {
        val work = alarm(RepeatRule.ChinaWorkdays)
        val rest = alarm(RepeatRule.ChinaHolidays)
        // 10-10 周六是调休补班日
        assertEquals(LocalTime.of(7, 0), work.timeOn(LocalDate.of(2026, 10, 10)))
        assertNull(rest.timeOn(LocalDate.of(2026, 10, 10)))
        // 10-01 国庆
        assertNull(work.timeOn(LocalDate.of(2026, 10, 1)))
        assertEquals(LocalTime.of(7, 0), rest.timeOn(LocalDate.of(2026, 10, 1)))
    }

    @Test
    fun `光闹钟时刻 = 响铃减提前量，去重升序`() {
        val at = LocalDateTime.of(2026, 9, 29, 7, 0)
        assertEquals(
            listOf(LocalDateTime.of(2026, 9, 29, 6, 50), LocalDateTime.of(2026, 9, 30, 7, 0)).map { it.epochMillis() },
            lightStartTimes(listOf(at.plusDays(1) to alarm(RepeatRule.ClassSchedule, lead = 0), at to alarm(RepeatRule.ClassSchedule, lead = 10), at.plusMinutes(5) to alarm(RepeatRule.ClassSchedule, lead = 15))),
        )
    }

    @Test
    fun `接下来几次响铃跨闹钟按时间排，跳过被通知关掉的那一次`() {
        val now = LocalDateTime.of(2026, 9, 28, 6, 0)
        val a = alarm(RepeatRule.Weekdays, LocalTime.of(7, 0), id = "a")
        val b = alarm(RepeatRule.Weekdays, LocalTime.of(6, 30), setOf(1), id = "b")
        val off = alarm(RepeatRule.Weekdays, LocalTime.of(6, 10), enabled = false, id = "off")
        val upcoming = upcomingOccurrences(listOf(a, b, off), now, count = 3)
        assertEquals(listOf(LocalDateTime.of(2026, 9, 28, 6, 30), LocalDateTime.of(2026, 9, 28, 7, 0), LocalDateTime.of(2026, 9, 29, 7, 0)), upcoming.map { it.first })
        val skipped = upcomingOccurrences(listOf(a, b), now, skip = mapOf(LocalDateTime.of(2026, 9, 28, 6, 30).epochMillis() to emptySet()), count = 1)
        assertEquals(LocalDateTime.of(2026, 9, 28, 7, 0), skipped.single().first)
        val both = upcoming.take(2).associate { it.first.epochMillis() to emptySet<String>() }
        assertEquals(upcoming.last(), upcomingOccurrences(listOf(a, b), now, both, count = 1).single())
    }

    @Test
    fun `节假日规则隔着长假也找得到下一次`() {
        // 9-28 起的下一个休息日是 10-01（国庆），而不是被 8 天窗口漏掉
        val rest = alarm(RepeatRule.ChinaHolidays)
        assertEquals(LocalDateTime.of(2026, 10, 1, 7, 0), rest.nextOccurrence(LocalDateTime.of(2026, 9, 28, 8, 0)))
    }

    @Test
    fun `响铃页取刚响过的那个闹钟，贪睡后再响还是它`() {
        val early = alarm(RepeatRule.Weekdays, LocalTime.of(7, 0), id = "early").copy(label = "起床")
        val late = alarm(RepeatRule.Weekdays, LocalTime.of(9, 0), id = "late").copy(label = "上课")
        assertEquals("起床", lastOccurrence(listOf(early, late), LocalDateTime.of(2026, 9, 28, 7, 5))?.label)
        // 上一次是昨天，已经超过 12 小时
        assertNull(lastOccurrence(listOf(early, late), LocalDateTime.of(2026, 9, 28, 6, 0)))
    }

    @Test
    fun `Flutter 版的存档照原样读得出来`() {
        val a = BirdAlarm.fromJson(JSONObject("""{"id":"1","hour":6,"minute":45,"repeatDays":[1,3],"repeatRule":"classSchedule","enabled":false,"label":"x","lightLeadMinutes":45,"noEarlyHour":8,"noEarlyMinute":0}"""))
        assertEquals(LocalTime.of(6, 45), a.time)
        assertEquals(setOf(1, 3), a.repeatDays)
        assertEquals(RepeatRule.ClassSchedule, a.rule)
        assertFalse(a.enabled)
        assertEquals(30, a.lightLeadMinutes) // 超出 0~30 的截断
        assertEquals(LocalTime.of(8, 0), a.noEarlyTime)
        // 更早的只有 useChinaWorkdays；没合并的测试包里的两条规则退回工作日
        assertEquals(RepeatRule.ChinaWorkdays, BirdAlarm.fromJson(JSONObject("""{"id":"2","useChinaWorkdays":true}""")).rule)
        assertEquals(RepeatRule.ChinaWorkdays, BirdAlarm.fromJson(JSONObject("""{"id":"3","repeatRule":"noEarlyClass"}""")).rule)
        // 来回一遍不丢字段
        assertEquals(a, BirdAlarm.fromJson(a.toJson()))
    }

    @Test
    fun `覆盖安装时只搬 Flutter 自己的条目，去掉前缀`() {
        val moved = flutterEntries(mapOf("flutter.bird_alarm_alarms" to "[]", "flutter.bird_alarm_fade_in_seconds" to 30L, "other" to "x", "flutter.nothing" to null))
        assertEquals(mapOf("bird_alarm_alarms" to "[]", "bird_alarm_fade_in_seconds" to 30L), moved)
    }

    @Test
    fun `在线节假日数据宽松解析`() {
        val body = """{"code":0,"holiday":{"01-01":{"holiday":true,"date":"2099-01-01"},"01-04":{"holiday":false,"date":"2099-01-04"},"01-05":{"holiday":"true","date":"2099-01-05"}}}"""
        assertTrue(ChinaHolidayData.merge(body))
        assertFalse(ChinaWorkdayCalendar.isWorkday(LocalDate.of(2099, 1, 1)))
        assertTrue(ChinaWorkdayCalendar.isWorkday(LocalDate.of(2099, 1, 4))) // 周日补班
        assertFalse(ChinaWorkdayCalendar.isWorkday(LocalDate.of(2099, 1, 5)))
        assertFalse(ChinaHolidayData.merge("不是 JSON"))
    }
}
