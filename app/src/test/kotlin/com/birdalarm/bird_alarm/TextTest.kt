package com.birdalarm.bird_alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Duration

/** 「距离下次响铃还有多久」、重复规则文案、每日一鸟的挑选。都是纯函数。 */
class TextTest {
    @Test
    fun `查询和录音文件的访问错误分别提示处理方法`() {
        for (code in listOf(401, 403)) {
            val error = HttpStatusException(code)
            assertEquals("xeno-canto 拒绝了请求，请在“设置”里检查 API Key", error.xenoQueryMessage())
            assertEquals("服务器拒绝下载这条录音，请选择其他录音", error.recordingDownloadMessage())
        }
        for (code in listOf(404, 410)) {
            assertEquals("找不到这条录音，请重新搜索", HttpStatusException(code).recordingDownloadMessage())
        }
        val invalid = org.junit.Assert.assertThrows(org.json.JSONException::class.java) { org.json.JSONObject("") }
        assertEquals("无法读取 xeno-canto 返回的录音列表，请稍后重试", invalid.xenoQueryMessage())
    }

    @Test
    fun `副标题省略已有名称同时保留不同的英文名和学名`() {
        assertEquals(emptyList<String>(), alternateNames("Check", "Check", ""))
        assertEquals(listOf("Cuculus canorus"), alternateNames("Common Cuckoo", " common cuckoo ", "Cuculus canorus"))
        assertEquals(listOf("Common Cuckoo", "Cuculus canorus"), alternateNames("大杜鹃", "Common Cuckoo", "Cuculus canorus"))
    }

    @Test
    fun `同名录音按音库顺序区分且单独命中后仍保留序号`() {
        val first = BirdSound("local-1", "Check", "", "", "用户上传", localMissing = true)
        val second = first.copy(id = "local-2", cnName = "check", enName = "morning", localMissing = false)
        val library = listOf(first, first.copy(id = "local-3", cnName = "清晨"), second)
        val ordinals = recordingOrdinals(library)
        assertEquals(mapOf("local-1" to 1, "local-2" to 2), ordinals)
        assertEquals(2, ordinals[searchRecordings("morning", library).first.single().id])
    }

    @Test
    fun `录音按名称搜索保留缺失条目并且只出现一次`() {
        val exact = BirdSound("local-1", "Check", "Check", "", "用户上传", localMissing = true)
        val partial = exact.copy(id = "local-2", cnName = "Check 2", enName = "Check 2")
        val bird = BirdSound("starter-1", "大杜鹃", "Common Cuckoo", "Cuculus canorus", "内置")
        val library = listOf(partial, bird, exact)
        assertEquals(listOf(exact, partial) to listOf(bird), searchRecordings(" check ", library))
        assertEquals(listOf(bird), searchRecordings("CANORUS", library).first)
        assertEquals(listOf(bird), searchRecordings("cuckoo", library).first)
        assertEquals(library, searchRecordings("  ", library).second)
    }

    @Test
    fun `完整鸟名优先于前面几十个部分匹配的鸟种`() {
        val data = org.json.JSONArray(java.io.File("src/main/assets/data/avilist_ioc_names.json").readText())
        val catalog = (0 until data.length()).map { index ->
            val item = data.getJSONObject(index)
            BirdName(item.optString("sci"), item.optString("display"), item.optString("cn"), item.optString("en"))
        }
        assertEquals(emptyList<BirdName>(), filterNames("  ", catalog))
        val shown = searchRecordings("雕", BirdAlarmAssets.starters).first.map { it.sciName }.toSet()
        val others = catalog.filter { it.matches("雕") && it.sci !in shown }.take(30)
        assertEquals(30, others.size)
        assertEquals(others, filterNames("雕", catalog, shown))
        for (query in listOf("鹪鹩", "莺雀", "麻雀")) {
            val result = filterNames(" $query ", catalog)
            val target = catalog.first { it.cn == query }
            assertEquals(target, result.first())
            assertEquals(listOf(target) + catalog.filter { it != target && it.matches(query) }.take(29), result)
            assertEquals(target, filterNames(target.sci.uppercase(), catalog).first())
            assertEquals(target, filterNames(target.en.lowercase(), catalog).first())
        }
    }

    private val now = LocalDateTime.of(2026, 7, 26, 22, 0)

    @Test
    fun `按剩余时间挑单位`() {
        assertEquals("不到 1 分钟", countdownText(now, now.plusSeconds(30)))
        assertEquals("42 分钟", countdownText(now, now.plusMinutes(42)))
        assertEquals("8 小时 12 分钟", countdownText(now, now.plusHours(8).plusMinutes(12)))
        assertEquals("9 小时", countdownText(now, now.plusHours(9)))
        assertEquals("2 天 3 小时", countdownText(now, now.plusDays(2).plusHours(3)))
        assertEquals("3 天", countdownText(now, now.plusDays(3)))
        assertEquals("距离下次响铃还有 42 分钟", nextRingStatus(now, now.plusMinutes(42)))
    }

    @Test
    fun `倒计时跟随贪睡到期时刻及显示单位刷新`() {
        assertEquals(28_801L, countdownRefreshMillis(Duration.ofMillis(268_800)))
        assertEquals(1L, countdownRefreshMillis(Duration.ofMinutes(1)))
        assertEquals(59_999L, countdownRefreshMillis(Duration.ofMillis(59_999)))
        assertEquals(1L, countdownRefreshMillis(Duration.ofDays(1)))
        assertEquals(1_800_001L, countdownRefreshMillis(Duration.ofMinutes(1470)))
    }

    @Test
    fun `贪睡的最后一分钟使用完整语句`() {
        assertEquals("距离下次响铃还有 1 分钟", nextRingStatus(Duration.ofSeconds(60)))
        assertEquals("距离下次响铃不到 1 分钟", nextRingStatus(Duration.ofMillis(59_999)))
    }

    @Test
    fun `没有闹钟或时刻已过时不显示倒计时`() {
        assertNull(countdownText(now, null))
        assertNull(countdownText(now, now.minusMinutes(1)))
        assertEquals("暂无启用的闹钟", nextRingStatus(now, null))
    }

    @Test
    fun `重复规则的文案`() {
        fun weekdays(vararg d: Int) = repeatText(BirdAlarm("x", LocalTime.of(7, 0), d.toSet(), RepeatRule.Weekdays, true, ""))
        // 一天都不选按每天响（排程就是这么算的），文案不能写成只响一次
        assertEquals("每天", weekdays())
        assertEquals("每天", weekdays(1, 2, 3, 4, 5, 6, 7))
        assertEquals("周一至周五", weekdays(1, 2, 3, 4, 5))
        assertEquals("周一 周三", weekdays(3, 1))
        assertEquals("今天 07:30", shortDateTime(LocalDateTime.of(2026, 7, 26, 7, 30), LocalDate.of(2026, 7, 26)))
        assertEquals("9月1日 06:50", shortDateTime(LocalDateTime.of(2026, 9, 1, 6, 50), LocalDate.of(2026, 7, 26)))
    }

    private fun names(count: Int) = (0 until count).map { BirdName("Genus species$it", "鸟$it", "鸟$it", "Bird $it") }

    @Test
    fun `每日一鸟同一天固定同一只，隔天自动换`() {
        val names = names(500)
        val today = pickDailyBird(names, LocalDate.of(2026, 7, 26))
        assertEquals(today, pickDailyBird(names, LocalDate.of(2026, 7, 26)))
        assertNotEquals(today, pickDailyBird(names, LocalDate.of(2026, 7, 27)))
    }

    @Test
    fun `名录还没加载好时没有每日一鸟，没有中文名的不进候选`() {
        assertNull(pickDailyBird(emptyList(), LocalDate.of(2026, 7, 26)))
        val picked = pickDailyBird(listOf(BirdName("Genus a", "A", "", "A"), BirdName("Genus b", "乙", "乙", "B")), LocalDate.of(2026, 7, 26))
        assertEquals("Genus b", picked?.sci)
    }
}
