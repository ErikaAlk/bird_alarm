package com.birdalarm.bird_alarm

import android.content.Context
import android.content.SharedPreferences
import java.net.URLEncoder
import java.time.LocalDate
import kotlinx.coroutines.delay
import org.json.JSONObject

internal const val CHORUS = "dawn_chorus"
internal const val QUIZ = "bird_quiz"
internal const val CITY = "dawn_city"
internal const val LOCAL = "dawn_local"
private fun monthKey(month: Int) = "dawn_species_$month"

internal data class BirdCity(val name: String, val lat: Double, val lng: Double)

internal fun findCities(query: String): List<BirdCity> {
    val text = query.trim()
    val search = if (android.os.Build.VERSION.SDK_INT >= 29 && text.any { it in '一'..'鿿' }) {
        android.icu.text.Transliterator.getInstance("Han-Latin; Latin-ASCII")
            .transliterate(text.removeSuffix("市")).replace(" ", "")
    } else text
    val name = URLEncoder.encode(search, "UTF-8")
    val url = "https://geocoding-api.open-meteo.com/v1/search?name=$name&language=zh&count=5"
    val cities = JSONObject(Http.get(url)).optJSONArray("results") ?: return emptyList()
    return List(cities.length()) { index ->
        val city = cities.getJSONObject(index)
        val label = listOf("country", "admin1", "admin2", "name").map { city.optString(it) }
            .distinctBy { it.removeSuffix("市") }
            .filter { it.isNotBlank() }.distinct().joinToString(" · ")
        BirdCity(label, city.getDouble("latitude"), city.getDouble("longitude"))
    }
}

internal suspend fun birdCalendar(city: BirdCity, progress: (Int) -> Unit): Map<Int, Set<String>> =
    (1..12).associateWith { month ->
        if (month > 1) delay(1100)
        progress(month)
        val url = "https://api.inaturalist.org/v2/observations/species_counts?lat=${city.lat}&lng=${city.lng}" +
            "&radius=100&month=$month&taxon_id=3&quality_grade=research&per_page=500&fields=taxon.name"
        val rows = JSONObject(Http.get(url)).getJSONArray("results")
        (0 until rows.length()).mapTo(linkedSetOf()) { rows.getJSONObject(it).getJSONObject("taxon").getString("name") }
    }

internal fun SharedPreferences.Editor.calendar(city: String, months: Map<Int, Set<String>>) = apply {
    putString(CITY, city)
    putBoolean(LOCAL, true)
    months.forEach { (month, names) -> putStringSet(monthKey(month), names) }
}

internal fun SharedPreferences.localSpecies(month: Int) = getStringSet(monthKey(month), null).orEmpty()

// 旧版可能同时开启两项。首次解锁前响铃也按单鸟挑战处理。
internal fun SharedPreferences.chorusEnabled() = getBoolean(CHORUS, false) && !getBoolean(QUIZ, false)

internal fun selectSpecies(paths: List<String>, species: JSONObject, nearby: Set<String>?): List<String> {
    if (nearby == null) return paths
    val groups = paths.groupBy { species.optString(it) }
    val matches = groups.filterKeys { it.isNotBlank() && it in nearby }
    return matches.values.map { it.random() }.ifEmpty { paths }
}

internal fun dawnPool(context: Context): List<String> {
    val prefs = nativePrefs(context)
    val names = JSONObject(prefs.getString("sound_species", "{}")!!)
    val local = if (prefs.getBoolean(LOCAL, false)) prefs.localSpecies(LocalDate.now().monthValue) else null
    val pool = selectSpecies(ringablePool(context), names, local)
    if (!prefs.chorusEnabled()) return pool
    return pool.groupBy { names.optString(it).ifBlank { it } }.values.map { it.random() }
}
