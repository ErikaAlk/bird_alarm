package com.birdalarm.bird_alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class BirdQuizTest {
    @Test
    fun `内置鸟鸣每轮只有一个正确选项且重建后顺序不变`() {
        for (sound in BirdAlarmAssets.starters) {
            val quiz = checkNotNull(BirdQuiz.create(sound, 123L))
            assertEquals(3, quiz.choices.size)
            assertEquals(3, quiz.choices.distinct().size)
            assertEquals(sound.cnName, quiz.answer)
            assertEquals(1, quiz.choices.count { it == quiz.answer })
            assertEquals(quiz, BirdQuiz.create(sound, 123L))
        }
    }

    @Test
    fun `下载录音的同种异名不能作为错误选项`() {
        val bird = BirdAlarmAssets.starters.first()
        val recording = BirdSound("xc", "四声杜鹃别名", bird.enName, bird.sciName, "xeno-canto")
        for (trigger in 1L..50L) {
            val quiz = checkNotNull(BirdQuiz.create(recording, trigger))
            assertEquals(recording.cnName, quiz.answer)
            assertFalse(bird.cnName in quiz.choices)
        }
    }

    @Test
    fun `未知鸟种和缺失名称的录音不出题`() {
        assertNull(BirdQuiz.create(BirdSound("local", "清晨", "", "", "用户上传"), 1L))
        assertNull(BirdQuiz.create(BirdAlarmAssets.starters.first().copy(cnName = " "), 1L))
    }
}
