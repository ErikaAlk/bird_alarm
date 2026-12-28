package com.birdalarm.bird_alarm

import kotlin.random.Random
import org.json.JSONObject

internal data class ChorusVoice(val path: String, val delayMillis: Long, val gain: Float) {
    fun volume(elapsedMillis: Long, alarmVolume: Float): Float {
        val progress = ((elapsedMillis - delayMillis) / 3000f).coerceIn(0f, 1f)
        return alarmVolume * gain * progress * progress
    }
}

internal fun chorusVoices(paths: List<String>): List<ChorusVoice> = paths.take(2).mapIndexed { index, path ->
    if (index == 0) ChorusVoice(path, 4000L, 0.34f) else ChorusVoice(path, 10000L, 0.22f)
}

internal fun chorusPaths(
    lead: String,
    pool: List<String>,
    species: JSONObject?,
    random: Random = Random.Default,
): List<String> {
    fun speciesOf(path: String): String? {
        val asset = path.removePrefix(BirdAlarmAssets.LEGACY_PREFIX)
        val starter = BirdAlarmAssets.starters.firstOrNull { it.assetPath == asset }
        return (starter?.sciName ?: species?.optString(path))?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    }
    val selected = mutableSetOf<String>()
    speciesOf(lead)?.let(selected::add)
    val paths = mutableListOf<String>()
    for (path in pool.shuffled(random)) {
        val name = speciesOf(path) ?: continue
        if (selected.add(name)) paths.add(path)
        if (paths.size == 2) break
    }
    return paths
}
