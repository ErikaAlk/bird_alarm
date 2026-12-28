package com.birdalarm.bird_alarm

import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DawnChorusTest {
    @Test
    fun `旧路径内置鸟鸣排除主鸟同种录音和未知伴奏`() {
        val lead = BirdAlarmAssets.starters.first()
        val pool = BirdAlarmAssets.sounds.take(2) + listOf("/同种", "/录音", "/另一条", "/未知", "/缺失")
        val species = JSONObject()
            .put("/同种", lead.sciName.uppercase())
            .put("/录音", "Parus cinereus")
            .put("/另一条", "Parus cinereus")
            .put("/未知", "")
        val paths = chorusPaths(BirdAlarmAssets.LEGACY_PREFIX + lead.assetPath, pool, species, Random(3))
        assertEquals(2, paths.size)
        assertTrue(BirdAlarmAssets.sounds[1] in paths)
        assertTrue("/录音" in paths || "/另一条" in paths)
    }

    @Test
    fun `首次解锁前内置音库可以合唱且不会重复主鸟`() {
        val pool = BirdAlarmAssets.sounds
        assertTrue(chorusPaths(pool.first(), pool.take(1), null).isEmpty())
        assertEquals(listOf(pool[1]), chorusPaths(pool.first(), pool.take(2), null))
        val paths = chorusPaths(pool.first(), pool, null)
        assertEquals(2, paths.distinct().size)
        assertTrue(paths.all { it in pool.drop(1) })
    }

    @Test
    fun `伴奏错峰渐入并跟随当前闹钟音量和恢复进度`() {
        val (first, second) = chorusVoices(BirdAlarmAssets.sounds.take(2))
        assertEquals(0f, first.volume(4000L, 1f), 0f)
        assertEquals(0.085f, first.volume(5500L, 1f), 0.0001f)
        assertEquals(0.17f, first.volume(9000L, 0.5f), 0.0001f)
        assertEquals(0f, second.volume(9000L, 1f), 0f)
        assertEquals(0f, second.volume(10000L, 1f), 0f)
        assertEquals(0.22f, second.volume(13000L, 1f), 0.0001f)
        assertEquals(0.22f, second.volume(60000L, 1f), 0.0001f)
    }
}
