package com.birdalarm.bird_alarm

import com.birdalarm.bird_alarm.ui.Swipe
import com.birdalarm.bird_alarm.ui.passedThreshold
import com.birdalarm.bird_alarm.ui.swipeOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 锁屏响铃页的盲操手势：上滑关闭 / 下滑贪睡，小幅滑动不算数；三种震法必须能闭眼分辨。 */
class RingGestureTest {
    @Test
    fun `服务重建只恢复本次短时测试且不打断贪睡`() {
        assertTrue(canResumeTest(20000L, 13000L, false))
        assertTrue(canResumeTest(20000L, 21000L, false))
        assertFalse(canResumeTest(20000L, 13000L, true))
        assertFalse(canResumeTest(20000L, 31000L, false))
        assertFalse(canResumeTest(20000L, 1000L, false))
        assertFalse(canResumeTest(0L, 1000L, false))
    }

    @Test
    fun `连续响起同一条鸟鸣时仅当前手势有效`() {
        val asset = "sounds/horornis_fortipes.m4a"
        assertTrue(matchesRingingRound(1000, 1000, asset))
        assertFalse(matchesRingingRound(1000, 2000, asset))
        assertFalse(matchesRingingRound(2000, 2000, null))
        assertTrue(matchesRingingRound(2000, 2000, asset))
    }

    @Test
    fun `未播放的服务和上一轮服务不能终止新一轮响铃`() {
        val asset = "sounds/cuculus_canorus.m4a"
        assertFalse(matchesRingingRound(0, 0, asset))
        assertFalse(matchesRingingRound(0, 2000, asset))
        assertFalse(matchesRingingRound(1999, 2000, asset))
        assertTrue(matchesRingingRound(2000, 2000, asset))
    }

    @Test
    fun `短滑后停住再松手不使用先前的甩动速度`() {
        assertEquals(Swipe.None, swipeOutcome(-70f, -1200f, heldMillis = 500))
        assertEquals(Swipe.None, swipeOutcome(70f, 1200f, heldMillis = 500))
        assertEquals(Swipe.Snooze, swipeOutcome(125f, 0f, heldMillis = 500))
        assertEquals(Swipe.Dismiss, swipeOutcome(-70f, -1200f, heldMillis = 10))
    }

    @Test
    fun `越线后以提示为准，反向收回不触发另一动作`() {
        assertEquals(Swipe.Snooze, swipeOutcome(130f, -1000f))
        assertEquals(Swipe.Dismiss, swipeOutcome(-130f, 1000f))
        assertEquals(Swipe.None, swipeOutcome(50f, -1000f))
        assertEquals(Swipe.None, swipeOutcome(-50f, 1000f))
        assertEquals(Swipe.None, swipeOutcome(-30f, -1100f, crossedDuringDrag = true))
        assertEquals(Swipe.None, swipeOutcome(30f, 1100f, crossedDuringDrag = true))
    }

    @Test
    fun `上滑关闭，下滑贪睡`() {
        assertEquals(Swipe.Dismiss, swipeOutcome(-200f, 0f))
        assertEquals(Swipe.Snooze, swipeOutcome(200f, 0f))
        // 距离不够但甩得快也算
        assertEquals(Swipe.Dismiss, swipeOutcome(-40f, -1200f))
        assertEquals(Swipe.Snooze, swipeOutcome(40f, 1200f))
    }

    @Test
    fun `蹭一下（不到阈值）什么也不会发生，也不震`() {
        assertEquals(Swipe.None, swipeOutcome(-60f, -300f))
        assertEquals(Swipe.None, swipeOutcome(60f, 300f))
        assertFalse(passedThreshold(-60f))
        assertFalse(passedThreshold(119f))
        assertTrue(passedThreshold(-120f))
    }

    @Test
    fun `关闭、贪睡、越线三种震法互不相同`() {
        val patterns = HapticPattern.entries.map { it.timings.toList() to it.amplitudes.toList() }
        assertEquals(patterns.size, patterns.toSet().size)
        // 关闭是一记长震，贪睡是三记短震
        assertEquals(1, HapticPattern.Dismiss.amplitudes.count { it > 0 })
        assertEquals(3, HapticPattern.Snooze.amplitudes.count { it > 0 })
        assertTrue(HapticPattern.Dismiss.timings.max() > HapticPattern.Snooze.timings.max())
    }
}
