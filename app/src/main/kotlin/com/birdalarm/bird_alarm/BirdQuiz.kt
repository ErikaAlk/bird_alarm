package com.birdalarm.bird_alarm

import kotlin.random.Random

internal data class BirdQuiz(val answer: String, val choices: List<String>) {
    companion object {
        fun create(sound: BirdSound, trigger: Long): BirdQuiz? {
            val answer = sound.cnName.trim()
            val species = sound.sciName.trim()
            if (species.isEmpty() || answer.isEmpty()) return null

            // 同一轮旋转屏幕或重建页面后保持选项顺序。排除同种异名和同名录音。
            val random = Random(trigger)
            val others = BirdAlarmAssets.starters
                .filterNot { it.sciName.equals(species, ignoreCase = true) }
                .map { it.cnName }
                .distinct()
                .filterNot { it == answer }
                .shuffled(random)
                .take(2)
            return BirdQuiz(answer, (others + answer).shuffled(random))
        }
    }
}
