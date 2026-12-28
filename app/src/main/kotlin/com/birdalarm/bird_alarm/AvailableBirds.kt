package com.birdalarm.bird_alarm

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.concurrent.TimeUnit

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

internal data class BatchProgress(val done: Int, val total: Int, val text: String)

/** [limit] 为 null 时下载全部 [birds]，否则从中下载这么多种。 */
internal data class BatchRemaining(val birds: List<String>, val limit: Int?) {
    fun toJson(): String = JSONObject().put("birds", JSONArray(birds)).apply { if (limit != null) put("limit", limit) }.toString()

    companion object {
        fun fromJson(text: String): BatchRemaining {
            val json = JSONObject(text)
            val birds = json.getJSONArray("birds")
            return BatchRemaining(List(birds.length()) { birds.getString(it) }, if (json.has("limit")) json.getInt("limit") else null)
        }
    }
}

/** 一种鸟的检查结果。[sound] 为 null 表示没有可用录音，[time] 是检查时的系统时间。 */
internal data class CheckedBird(val sound: BirdSound?, val time: Long) {
    /** 以后可能有人上传新录音，没有可用录音的结果只保留 30 天。 */
    fun expired(now: Long) = sound == null && now - time >= TimeUnit.DAYS.toMillis(30)

    companion object {
        fun toJson(checked: Map<String, CheckedBird>): String = JSONObject().apply {
            for ((sci, bird) in checked) put(sci, JSONObject().put("time", bird.time).apply { bird.sound?.let { put("sound", it.toJson()) } })
        }.toString()

        fun fromJson(text: String): Map<String, CheckedBird> {
            val json = JSONObject(text)
            return json.keys().asSequence().associateWith { sci ->
                json.getJSONObject(sci).let { CheckedBird(it.optJSONObject("sound")?.let(BirdSound::fromJson), it.getLong("time")) }
            }
        }
    }
}

private enum class BatchHalt { User, System }

/** 连续失败这么多条时停止批量下载，多半是断网或存储空间已满。 */
private const val MAX_FAILURES = 3

/**
 * 同一物种只查一次，结果保存在本机。只在下载和选取每日一鸟时查询，每日一鸟和实际下载使用同一条录音。
 */
internal object AvailableBirds {
    private val lock = Mutex()
    private lateinit var checkedFile: AtomicFile
    private val checked = mutableStateMapOf<String, CheckedBird>()
    private var nextQuery = 0L
    private var generation = 0
    var queued by mutableStateOf<Set<String>>(emptySet())
        private set
    var batchStatus by mutableStateOf("")
        private set
    var running by mutableStateOf(false)
        private set
    /** 中断后尚未下载的部分，保存在本机，可以继续下载。 */
    var remaining by mutableStateOf<BatchRemaining?>(null)
        private set
    private val mutableProgress = MutableStateFlow<BatchProgress?>(null)
    /** 供 [BirdDownloadService] 更新通知，没有批量下载时为 null。 */
    val progress = mutableProgress.asStateFlow()
    private var halt by mutableStateOf<BatchHalt?>(null)
    val stoppedByUser get() = halt == BatchHalt.User

    /** 读取已保存的检查结果，先于鸟种名录完成。 */
    suspend fun load(context: Context) {
        checkedFile = AtomicFile(File(context.noBackupFilesDir, "bird_recordings.json"))
        checked.putAll(withContext(Dispatchers.IO) {
            if (checkedFile.baseFile.exists()) CheckedBird.fromJson(checkedFile.readFully().decodeToString()) else emptyMap()
        })
    }

    private suspend fun saveChecked() {
        val snapshot = checked.toMap()
        withContext(Dispatchers.IO) { checkedFile.replace(CheckedBird.toJson(snapshot)) }
    }

    private fun AtomicFile.replace(text: String) {
        val stream = startWrite()
        stream.write(text.encodeToByteArray())
        finishWrite(stream)
    }

    /** 更换密钥时中止进行中的查询。检查结果与密钥无关，继续保留。 */
    fun keyChanged() {
        generation++
        if (!running) batchStatus = ""
    }

    fun invalidate(sound: BirdSound) {
        if (checked[sound.sciName]?.sound?.id == sound.id) checked.remove(sound.sciName)
    }

    private fun known(bird: BirdName) = checked[bird.sci]?.takeIf { !it.expired(System.currentTimeMillis()) }

    fun verified(bird: BirdName) = known(bird)?.sound

    fun unavailable(bird: BirdName) = known(bird).let { it != null && it.sound == null }

    /** 优先使用已保存的结果。[forDownload] 时先确认录音文件仍然有效，失效则重新查询。 */
    suspend fun lookup(bird: BirdName, forDownload: Boolean = false): BirdSound? = lock.withLock {
        val version = generation
        known(bird)?.let { saved ->
            val url = saved.sound?.url
            if (url == null || !forDownload || withContext(Dispatchers.IO) { Http.hasAudio(url) }) return saved.sound
            checked.remove(bird.sci)
        }
        val parts = bird.sci.trim().split(' ')
        if (parts.size < 2) return null
        val url = Store.xenoUrl("gen:${parts[0]} sp:${parts[1]} q:\">C\"", 100) ?: return null
        delay((nextQuery - SystemClock.elapsedRealtime()).coerceAtLeast(0))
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
        checked[bird.sci] = CheckedBird(sound, System.currentTimeMillis())
        saveChecked()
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

    /** 当前录音完成后停止，并放弃剩余部分。 */
    fun stop() {
        if (!running) return
        halt = BatchHalt.User
        report("当前录音完成后停止")
    }

    /** 系统不再允许后台下载时调用。当前录音完成后停止，剩余部分可以继续下载。 */
    fun interrupt() {
        if (running && halt == null) halt = BatchHalt.System
    }

    private fun report(text: String) {
        batchStatus = text
        mutableProgress.value = mutableProgress.value?.copy(text = text)
    }

    private fun remainingFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, "bird_downloads.json"))

    suspend fun loadRemaining(context: Context) {
        if (running || remaining != null) return
        val saved = withContext(Dispatchers.IO) {
            remainingFile(context).run { if (baseFile.exists()) BatchRemaining.fromJson(readFully().decodeToString()) else null }
        }
        if (!running) remaining = saved
    }

    private suspend fun saveRemaining(context: Context, value: BatchRemaining?) {
        remaining = value
        withContext(Dispatchers.IO) {
            val target = remainingFile(context)
            if (value == null) target.delete()
            else target.replace(value.toJson())
        }
    }

    /** 继续上次中断的批量下载。鸟种名录须已读取。 */
    fun resume(context: Context) {
        val saved = remaining ?: return
        val names = Store.names.associateBy { it.sci }
        download(context, saved.birds.mapNotNull(names::get), saved.limit)
    }

    /**
     * 批量下载，退到后台后由 [BirdDownloadService] 保持运行。只能在应用位于前台时开始。
     * [limit] 不为 null 时按 [birds] 的顺序下载，直到新增这么多种。
     */
    fun download(context: Context, birds: List<BirdName>, limit: Int? = null) {
        if (running || Store.libraryReadOnly) return
        val app = context.applicationContext
        val pending = birds.filter {
            Store.soundFor(it)?.nativeRef == null && !unavailable(it) && !Store.isDownloading("species-${it.sci}")
        }
        if (pending.isEmpty()) {
            Store.scope.launch { saveRemaining(app, null) }
            Store.toast("没有需要下载的鸟鸣")
            return
        }
        val version = generation
        val total = limit?.coerceAtMost(pending.size) ?: pending.size
        halt = null
        running = true
        if (limit == null) queued = pending.mapTo(linkedSetOf()) { it.sci }
        mutableProgress.value = BatchProgress(0, total, "正在准备")
        BirdDownloadService.start(app)
        Store.scope.launch {
            var saved = 0
            var failed = 0
            var streak = 0
            var error: String? = null
            suspend fun keepFrom(index: Int) = saveRemaining(app,
                BatchRemaining(pending.drop(index).map { it.sci }, limit?.minus(saved)).takeIf { index < pending.size && saved < total })
            try {
                keepFrom(0)
                for ((index, bird) in pending.withIndex()) {
                    if (halt != null || version != generation || saved == total) break
                    val done = if (limit == null) index else saved
                    fun step(text: String) {
                        if (halt != null) return
                        mutableProgress.value = BatchProgress(done, total, text)
                        batchStatus = text
                    }
                    if (limit != null) queued = setOf(bird.sci)
                    var sound: BirdSound? = null
                    step("正在检查录音 ${done + 1}/$total")
                    queryData({ error = it }, xeno = true) { sound = lookup(bird, forDownload = true) }
                    if (error != null || halt != null || version != generation) break
                    val recording = sound
                    if (recording != null && Store.soundFor(bird)?.nativeRef == null) {
                        step("正在下载 ${done + 1}/$total · ${bird.display}")
                        Store.downloadNow(recording, "species-${bird.sci}")
                        if (Store.soundFor(bird)?.nativeRef == null) {
                            failed++
                            streak++
                        } else {
                            saved++
                            streak = 0
                        }
                    }
                    queued = queued - bird.sci
                    if (streak == MAX_FAILURES) {
                        error = "连续 $streak 条下载失败，请检查网络和存储空间"
                        break
                    }
                    // 连续失败的录音留在剩余部分，继续下载时重试
                    if (streak == 0) keepFrom(index + 1)
                }
                val interrupted = error != null || version != generation || halt == BatchHalt.System
                if (!interrupted) saveRemaining(app, null)
                batchStatus = when {
                    halt == BatchHalt.User -> "已停止批量下载，新增 $saved 种鸟鸣"
                    error != null -> "已下载 $saved 种。$error"
                    version != generation -> "密钥已更换，已下载 $saved 种"
                    halt == BatchHalt.System -> "后台下载时间已用完，已下载 $saved 种"
                    failed > 0 -> "新增 $saved 种鸟鸣，有 $failed 条下载失败"
                    limit != null && saved < total -> "新增 $saved 种鸟鸣，其余鸟种没有可用录音"
                    else -> "下载完成，新增 $saved 种鸟鸣"
                }
            } finally {
                queued = emptySet()
                running = false
                mutableProgress.value = null
            }
        }
    }
}
