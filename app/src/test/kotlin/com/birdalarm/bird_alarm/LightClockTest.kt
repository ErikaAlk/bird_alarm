package com.birdalarm.bird_alarm

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

/** 光闹钟的蓝牙帧和“该写成什么样”的计算。帧的样例来自 PROTOCOL.md 里实机收发过的数据。 */
class LightClockTest {
    @Test
    fun `恢复配置保留本机待取消地址并排除恢复后仍联动的地址`() {
        val old = "https://old.example.org"
        val active = "https://active.example.org"
        val local = LightHistory(old, directDeviceKey("A", old), setOf(active), 123L, "plan", "1000")
        val restored = LightHistory.decode(local.encode()).restored(active, directDeviceKey("B", active), 1000L)
        assertEquals(setOf(old), restored.pending)
        assertEquals(86401000L, restored.retryUntil)
        assertNull(restored.told)
        assertEquals("plan", restored.direct)
        assertEquals(restored, restored.restored(active, restored.device, 2000L))
        assertNull(local.restored(old, directDeviceKey("B", old), 1000L).told)
        val disabled = local.restored(null, local.device, 1000L)
        assertEquals(setOf(old, active), disabled.pending)
        assertEquals("1000", disabled.told)
        assertEquals(local, local.restored(old, local.device, 1000L))
    }

    @Test
    fun `光闹钟地址支持默认端口和局域网自定义端口并拦截越界端口`() {
        assertNull(lightEndpointError("  "))
        assertNull(lightEndpointError(" HTTPS://example.org/api/webhook/test "))
        assertEquals(8123, lightEndpoint("http://192.168.1.2:8123/api/webhook/test")?.port)
        assertEquals(65535, lightEndpoint("https://[::1]:65535/")?.port)
        for (url in listOf("http://host:0", "https://host:65536", "http://:8123", "ftp://host", "http://host:abc")) {
            assertNull(lightEndpoint(url))
            assertTrue(lightEndpointError(url) != null)
        }
    }

    @Test
    fun `相同推送记录跨午夜和亮灯时刻后显示下一次时间`() {
        val first = at(28, 7, 0).epochMillis()
        val second = at(29, 7, 0).epochMillis()
        val status = LightStatus("23:55 已推送", listOf(first, second))
        assertEquals("23:55 已推送，下次亮灯 明天 07:00", status.text(at(27, 23, 55).epochMillis()))
        assertEquals("23:55 已推送，下次亮灯 今天 07:00", status.text(at(28, 0, 0).epochMillis()))
        assertEquals("23:55 已推送，下次亮灯 明天 07:00", status.text(first))
        assertEquals("23:55 已推送，暂无要亮灯的闹钟", status.text(second))
        assertEquals("正在设置", LightStatus("正在设置").text(first))
    }

    @Test
    fun `清空地址后仅取消本机写给原绑定设备的日出`() {
        val pending = setOf("old", "other")
        val device = directDeviceKey("lamp", "old")
        assertEquals("old", pendingDirectEndpoint(true, "", "lamp", pending, device))
        assertEquals("old", pendingDirectEndpoint(false, "", "lamp", pending, device))
        assertEquals("old", pendingDirectEndpoint(false, "other", "lamp", pending, device))
        assertNull(pendingDirectEndpoint(true, "new", "lamp", pending, device))
        assertNull(pendingDirectEndpoint(false, "old", "different", pending, device))
        assertNull(pendingDirectEndpoint(false, "", "lamp", setOf("other"), device))
    }

    @Test
    fun `换地址后同一绑定仅在确认关闭日出时匹配旧地址`() {
        val device = directDeviceKey("lamp", "old")
        val pending = setOf("old", "other")
        fun source(plan: LightPlan) = pendingDirectEndpoint(true, "new", "lamp", pending, device, plan)
        assertEquals("old", source(lightPlan(emptyList(), at(28, 6, 0))))
        assertNull(source(LightPlan.On(at(28, 7, 0), 1)))
        assertNull(source(LightPlan.Glowing(at(28, 7, 40))))
        assertNull(pendingDirectEndpoint(true, "new", "different", pending, device, LightPlan.Off))
        assertNull(pendingDirectEndpoint(true, "new", "lamp", setOf("other"), device, LightPlan.Off))
        assertNull(pendingDirectEndpoint(true, "new", "lamp", pending, null, LightPlan.Off))
    }

    @Test
    fun `直连日出按星期重复即使超过 HA 取消期限仍需复查`() {
        val pending = setOf("old")
        assertEquals(java.time.Duration.ofHours(6), unlinkRetryDelay(pending, 10, 11, "old"))
        assertNull(unlinkRetryDelay(pending, 10, 11, null))
        assertEquals(java.time.Duration.ofMinutes(30), unlinkRetryDelay(pending, 10, 9, null))
        assertNull(unlinkRetryDelay(emptySet(), 10, 9, null))
        assertNull(unlinkRetryDelay(pending, 10, 11, "unrelated"))
    }

    @Test
    fun `春季跳时后保护仍在亮灯的日出`() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        val start = LocalDateTime.of(2026, 3, 29, 1, 50)
        val plan = LightPlan.On(start, 64)
        assertTrue(plan.isGlowing(start.plusMinutes(75), zone))
        assertFalse(plan.isGlowing(start.plusMinutes(100), zone))
    }

    @Test
    fun `蓝牙只记实际写入的时刻以免误判日出仍在进行`() {
        val times = listOf(at(28, 6, 0), at(28, 6, 30), at(28, 7, 0), at(29, 6, 0), at(28, 6, 0).plusWeeks(1))
        val told = lightPlan(times, at(28, 5, 0)).programmedTimes(times)
        val now = at(28, 6, 41)
        assertEquals(LightPlan.On(at(28, 7, 0), 1), lightPlan(told.filter { it <= now } + times.filter { it > now }, now))
        assertEquals(listOf(times[0], times[3]), told)
        assertTrue(LightPlan.Off.programmedTimes(times).isEmpty())
    }

    @Test
    fun `取消联动时只匹配仍启用且时间星期完全一致的计划`() {
        val plan = LightPlan.On(LocalDateTime.of(2026, 12, 26, 7, 0), 32)
        val alarm = SunriseAlarm(1, 2, 7, LocalTime.of(7, 0), 32, 15, true)
        assertTrue(alarm.matches(plan))
        assertFalse(alarm.copy(enabled = false).matches(plan))
        assertFalse(alarm.copy(weekdays = 64).matches(plan))
        assertFalse(alarm.copy(time = LocalTime.NOON).matches(plan))
        assertFalse(plan.isGlowing(plan.next.minusSeconds(1)))
        assertTrue(plan.isGlowing(plan.next))
        assertTrue(plan.isGlowing(plan.next.plusWeeks(1).plusMinutes(39)))
        assertFalse(plan.isGlowing(plan.next.plusMinutes(40)))
        assertFalse(plan.isGlowing(plan.next.plusDays(1)))
        assertTrue(alarm.isGlowing(plan.next.plusMinutes(5)))
        assertFalse(alarm.copy(enabled = false).isGlowing(plan.next.plusMinutes(5)))
        assertTrue(alarm.copy(time = LocalTime.of(23, 55)).isGlowing(plan.next.plusDays(1).toLocalDate().atStartOfDay()))
    }

    @Test
    fun `拒绝时间字段非法的日出应答`() {
        val frame = LightProtocol.Frame(LightProtocol.REPLY_READ_ALARM, listOf(1, 0, 0, 5, 0, 1, 7, 60, 30, 1))
        org.junit.Assert.assertNull(LightProtocol.sunriseFrom(frame))
    }

    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // 2026-09-28 是周一
    private fun at(day: Int, hour: Int, minute: Int) = LocalDateTime.of(2026, 9, day, hour, minute)

    @Test
    fun `帧和校验与实机一致`() {
        assertArrayEquals(hex("F5A202010A3B"), LightProtocol.frame(0xA2, 1, 10))
        assertArrayEquals(hex("F50108A837000000001234"), LightProtocol.handshake("000000001234").dropLast(1).toByteArray())
    }

    @Test
    fun `一次通知里的多帧都拆得开，校验错的丢掉`() {
        val a = LightProtocol.frame(0x02, 0xA8, 0x37)
        val b = LightProtocol.frame(0xA2, 1, 3)
        assertEquals(listOf(0x02, 0xA2), LightProtocol.split(a + b).map { it.cmd })
        a[a.size - 1] = (a.last().toInt() xor 1).toByte()
        assertEquals(listOf(0xA2), LightProtocol.split(a + b).map { it.cmd })
    }

    @Test
    fun `日出唤醒读写一致，每个小时都换算得回来`() {
        val alarm = SunriseAlarm(0, 0, 0, LocalTime.of(6, 59), 0x7F, 30, true)
        assertArrayEquals(intArrayOf(0, 0, 0, 0, 0x7F, 6, 59, 30, 1), alarm.encode())
        for (h in 0..23) {
            val each = alarm.copy(time = LocalTime.of(h, 7))
            assertEquals(each, SunriseAlarm.decode(each.encode().toList()))
        }
    }

    @Test
    fun `只勾 7 天内同一时刻要亮的星期，其他字段不动`() {
        val times = listOf(at(28, 6, 50), at(29, 8, 20), at(30, 6, 50))
        val plan = lightPlan(times, at(27, 22, 0))
        assertEquals(LightPlan.On(at(28, 6, 50), 0b0000101), plan)
        val before = SunriseAlarm(1, 2, 7, LocalTime.of(9, 0), 0x7F, 15, false)
        assertEquals(before.copy(time = LocalTime.of(6, 50), weekdays = 0b0000101, enabled = true), before.with(plan))
        // 周一亮完换成周二
        assertEquals(LightPlan.On(at(29, 8, 20), 0b0000010), lightPlan(times, at(28, 7, 31)))
    }

    @Test
    fun `正在亮时不改，7 天内没有就关掉`() {
        val times = listOf(at(28, 6, 50), at(29, 8, 20))
        assertEquals(LightPlan.Glowing(at(28, 7, 30)), lightPlan(times, at(28, 7, 0)))
        assertEquals(LightPlan.Off, lightPlan(times, at(20, 6, 0)))
        assertEquals(LightPlan.Off, lightPlan(emptyList(), at(20, 6, 0)))
    }

    @Test
    fun `等待 HA 超时期间未写入的时刻不会阻止下一次蓝牙亮灯`() {
        val first = at(28, 7, 0).epochMillis()
        val second = at(28, 7, 15).epochMillis()
        val request = validLightTimes(listOf(first, second), emptyList(), first - 1000)
        val now = first + 3000
        val waiting = validLightTimes(request, emptyList(), now)
        assertEquals(listOf(second), waiting)
        assertEquals(LightPlan.On(at(28, 7, 15), 1), lightPlan(waiting.map(::millisToLocal), millisToLocal(now)))
        assertEquals(request, validLightTimes(request, listOf(first), now))
        assertEquals(listOf(second), validLightTimes(request, emptyList(), first))
    }

    @Test
    fun `同刻亮灯取最大提前量且尊重停用和单独跳过`() {
        val a = BirdAlarm("a", LocalTime.of(7, 0), emptySet(), RepeatRule.Weekdays, true, "", 0)
        val b = a.copy(id = "b", lightLeadMinutes = 30)
        val now = at(28, 6, 0).epochMillis()
        val ring = at(28, 7, 0).epochMillis()
        val early = at(28, 6, 30).epochMillis()
        val times = upcomingLightTimes(listOf(a, b), emptyMap(), emptyList(), now)
        assertEquals(early, times.first())
        assertEquals(times, upcomingLightTimes(listOf(b, a), emptyMap(), emptyList(), now))
        val late = at(28, 6, 45).epochMillis()
        assertEquals(ring, upcomingLightTimes(listOf(a, b), emptyMap(), listOf(ring), late).first())
        assertEquals(ring, upcomingLightTimes(listOf(b, a), emptyMap(), emptyList(), early + 3000).first())
        val active = upcomingLightTimes(listOf(a, b), emptyMap(), listOf(early), late)
        assertEquals(early, active.first())
        assertFalse(ring in active)
        assertEquals(ring, upcomingLightTimes(listOf(a, b), mapOf(ring to setOf("b")), emptyList(), now).first())
        assertEquals(ring, upcomingLightTimes(listOf(a, b.copy(enabled = false)), emptyMap(), emptyList(), now).first())
        assertEquals(listOf("a", "b"), regularQueue(listOf(a, b), now, emptyMap(), null, emptySet()).getValue(ring).toList())
    }

    @Test
    fun `正在亮的那一次留在时刻表里，闹钟响过或删掉都一样`() {
        val alarm = BirdAlarm("a", LocalTime.of(7, 0), emptySet(), RepeatRule.Weekdays, true, "", 10)
        val told = listOf(at(28, 6, 50), at(29, 6, 50))
        fun times(now: LocalDateTime, alarms: List<BirdAlarm>) =
            lightTimes(upcomingOccurrences(alarms, now), told.map { it.epochMillis() }, now.epochMillis()).map(::millisToLocal)
        assertEquals(listOf(at(28, 6, 50), at(29, 6, 50)), times(at(28, 7, 5), listOf(alarm)).take(2))
        assertEquals(listOf(at(28, 6, 50)), times(at(28, 6, 55), emptyList()))
        assertEquals(emptyList<LocalDateTime>(), times(at(28, 6, 45), emptyList()))
        // 亮完 40 分钟后不再保留
        assertEquals(at(29, 6, 50), times(at(28, 7, 30), listOf(alarm)).first())
        // 没告诉过灯的，亮灯时刻已过就不补
        assertEquals(at(29, 6, 50).epochMillis(), lightTimes(upcomingOccurrences(listOf(alarm), at(28, 6, 55)), emptyList(), at(28, 6, 55).epochMillis()).first())
    }

    @Test
    fun `绑定 ID 左补零，没绑定的值不认`() {
        assertEquals("00000000ABCD", LightProtocol.normalizeBindId(" abcd "))
        assertEquals("00000000000F", LightProtocol.normalizeBindId("F"))
        assertNull(LightProtocol.bindIdError("   "))
        assertTrue(LightProtocol.bindIdError("000")!!.contains("尚未绑定"))
        assertTrue(LightProtocol.bindIdError(" ffffffffffff ")!!.contains("尚未绑定"))
        assertTrue(LightProtocol.bindIdError("G")!!.contains("A 到 F"))
        assertNull(LightProtocol.normalizeBindId("0"))
        assertNull(LightProtocol.normalizeBindId("FFFFFFFFFFFF"))
        assertNull(LightProtocol.normalizeBindId("1234567890123"))
        assertEquals("000000001234", LightProtocol.advertisedBindId(hex("000000001234" + "010203040506")))
    }
}
