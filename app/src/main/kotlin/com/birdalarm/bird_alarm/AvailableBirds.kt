package com.birdalarm.bird_alarm

import android.os.SystemClock
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.time.LocalDate

internal fun recordingUrl(record: JSONObject): String? {
    val id = record.optStringOrNull("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return null
    val file = record.optStringOrNull("file")?.trim().orEmpty()
    if (file.isBlank() || file == "null") return null
    return when {
        file.startsWith("//") -> "https:$file"
        file.startsWith("https://") -> file
        file == "http://xeno-canto.org/$id/download" -> "https://xeno-canto.org/$id/download"
        else -> null
    }
}

internal fun localCandidates(names: List<BirdName>, months: Map<Int, Set<String>>, month: Int): List<BirdName> {
    val current = months[month].orEmpty()
    val nearby = months.values.flatten().toSet()
    return names.filter { it.sci in nearby }.distinctBy { it.sci }.sortedByDescending { it.sci in current }
}

internal fun offlineBirds(names: List<BirdName>, library: List<BirdSound>): List<BirdName> {
    val local = library.filter { it.nativeRef != null }.mapTo(hashSetOf()) { it.sciName }
    return names.filter { it.sci.isNotBlank() && it.sci in local }
}

/** 同一物种只查一次。查询、目录、每日一鸟和实际下载都使用同一条已确认的录音。 */
internal object AvailableBirds {
    private val lock = Mutex()
    private data class Checked(val sound: BirdSound?, val time: Long)
    private val checked = mutableStateMapOf<String, Checked>()
    private var nextQuery = 0L
    private var generation = 0
    var queued by mutableStateOf<Set<String>>(emptySet())
        private set
    var batchStatus by mutableStateOf("")
        private set
    private var stopAfterCurrent = false

    fun clear() {
        generation++
        checked.clear()
        if (queued.isEmpty()) batchStatus = ""
    }

    fun invalidate(sound: BirdSound) {
        if (checked[sound.sciName]?.sound?.id == sound.id) checked.remove(sound.sciName)
    }

    private fun recent(bird: BirdName) = checked[bird.sci]?.takeIf { SystemClock.elapsedRealtime() - it.time < 30 * 60_000 }

    fun verified(bird: BirdName) = recent(bird)?.sound

    suspend fun lookup(bird: BirdName): BirdSound? = lock.withLock {
        val version = generation
        val now = SystemClock.elapsedRealtime()
        recent(bird)?.let { return it.sound }
        val parts = bird.sci.trim().split(' ')
        if (parts.size < 2) return null
        val url = Store.xenoUrl("gen:${parts[0]} sp:${parts[1]} q:\">C\"", 100) ?: return null
        delay((nextQuery - now).coerceAtLeast(0))
        if (version != generation) return null
        nextQuery = SystemClock.elapsedRealtime() + 1100
        val sound = withContext(Dispatchers.IO) {
            val recordings = Store.parseXeno(Http.get(url, timeoutMs = 25_000, followRedirects = false))
            recordings.firstOrNull {
                ensureActive()
                it.sciName.equals(bird.sci, ignoreCase = true) && Http.hasAudio(checkNotNull(it.url))
            }
        }?.copy(cnName = bird.display, enName = bird.en, sciName = bird.sci)
        if (version != generation) return null
        checked[bird.sci] = Checked(sound, SystemClock.elapsedRealtime())
        sound
    }

    suspend fun daily(names: List<BirdName>, day: LocalDate): BirdName? {
        if (Store.settings.xenoApiKey.isBlank()) return null
        val candidates = names.filter { it.cn.isNotBlank() }.toMutableList()
        repeat(5) {
            val bird = pickDailyBird(candidates, day) ?: return null
            if (Store.soundFor(bird)?.nativeRef != null || lookup(bird) != null) return bird
            candidates.remove(bird)
        }
        return null
    }

    fun stop() {
        stopAfterCurrent = true
        batchStatus = "当前录音完成后停止"
    }

    fun downloadAll(birds: List<BirdName>) {
        if (queued.isNotEmpty() || Store.libraryReadOnly) return
        val pending = birds.filter { Store.soundFor(it)?.nativeRef == null && !Store.isDownloading("species-${it.sci}") }
            .associateWith { recent(it) }
        if (pending.isEmpty()) return
        val version = generation
        stopAfterCurrent = false
        queued = pending.keys.mapTo(linkedSetOf()) { it.sci }
        Store.scope.launch {
            var failed = 0
            var saved = 0
            var error: String? = null
            try {
                for ((index, entry) in pending.entries.withIndex()) {
                    if (stopAfterCurrent) break
                    val bird = entry.key
                    val position = "${index + 1}/${pending.size}"
                    var sound = entry.value?.sound
                    if (entry.value == null && version == generation) {
                        batchStatus = "正在检查录音 $position"
                        queryData({ error = it }, xeno = true) { sound = lookup(bird) }
                        if (error != null) break
                    }
                    if (stopAfterCurrent) break
                    if (sound != null && Store.soundFor(bird)?.nativeRef == null) {
                        batchStatus = "正在下载 $position · ${bird.display}"
                        Store.downloadNow(checkNotNull(sound), "species-${bird.sci}")
                        if (Store.soundFor(bird)?.nativeRef == null) failed++ else saved++
                    }
                    queued = queued - bird.sci
                }
                batchStatus = when {
                    stopAfterCurrent -> "已停止批量下载"
                    error != null -> "已下载 $saved 种。$error"
                    version != generation -> "密钥已更换，已下载 $saved 种，请重新检查目录"
                    failed > 0 -> "有 $failed 条下载失败，可重新下载"
                    else -> "已完成检查，新增 $saved 种鸟鸣"
                }
            } finally {
                queued = emptySet()
            }
        }
    }
}
