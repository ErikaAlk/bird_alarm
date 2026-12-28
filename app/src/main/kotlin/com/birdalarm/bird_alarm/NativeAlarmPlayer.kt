package com.birdalarm.bird_alarm

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import org.json.JSONObject

internal fun readableRecording(path: String, expectedBytes: Long? = null): Boolean {
    val file = File(path)
    if (!file.isFile || !file.canRead()) return false
    val actual = file.length()
    return actual > 0 && (expectedBytes == null || actual == expectedBytes)
}

/**
 * 响铃时能抽的鸟鸣：App 下发的完整音库（换行分隔，含下载到本机的），为空时回退内置 10 个。
 * 下载的在凭据加密存储里，手机重启后还没解锁时读不到（文件被删了也一样），这时只从内置的里抽，
 * 免得退成系统铃声、通知里的鸟名也对不上。
 */
fun ringablePool(raw: String?, sizes: JSONObject? = null): List<String> =
    raw?.split('\n')
        ?.filter { path ->
            when {
                path.isBlank() -> false
                path.startsWith("/") || File(path).isAbsolute -> readableRecording(path, sizes?.optLong(path)?.takeIf { it > 0 })
                else -> true
            }
        }
        ?.takeIf { it.isNotEmpty() }
        ?: BirdAlarmAssets.sounds

internal fun ringablePool(context: Context): List<String> {
    val prefs = nativePrefs(context)
    val sizes = prefs.getString(AlarmControl.SOUND_SIZES, null)?.let(::JSONObject)
    return ringablePool(prefs.getString("sound_pool", null), sizes)
}

object NativeAlarmPlayer {
    private var player: MediaPlayer? = null
    private val companions = mutableSetOf<MediaPlayer>()
    private const val CHORUS_PATHS = "ringing_chorus"
    private data class InterruptedSong(val lead: String, val chorus: String?)
    private var interruptedSong: InterruptedSong? = null

    fun onProcessStart(context: Context) {
        val prefs = nativePrefs(context)
        interruptedSong = prefs.getString("ringing_asset", null)?.let {
            InterruptedSong(it, prefs.getString(CHORUS_PATHS, null))
        }
        prefs.edit().remove("ringing_asset").remove(CHORUS_PATHS).remove("launch_alarm").apply()
    }

    fun restoreInterrupted(context: Context): Boolean {
        val song = interruptedSong ?: return false
        interruptedSong = null
        val prefs = nativePrefs(context)
        if (prefs.getLong(AlarmSoundService.SNOOZE_UNTIL, 0L) != 0L || prefs.contains("ringing_asset")) return false
        prefs.edit().putString("ringing_asset", song.lead).putString(CHORUS_PATHS, song.chorus).apply()
        return true
    }
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes).build()

    // 渐响：起始音量与调音步长。起点取 8%——再低在嘈杂环境里等于没响，太高就失去「不吓人」的意义。
    private const val FADE_START_VOLUME = 0.08f
    private const val FADE_STEP_MILLIS = 200L
    private val fadeHandler = Handler(Looper.getMainLooper())
    private var restart: Runnable? = null
    private var fadeStartedAt = 0L
    private var fadeSeconds = 0

    fun isPlaying(): Boolean = player?.isPlaying == true
    fun isPlayingOrRecovering(): Boolean = restart != null || isPlaying()

    // 首次解锁前也能读取渐响秒数。0 表示直接按设定音量播放。
    fun fadeInSeconds(context: Context): Int =
        nativePrefs(context)
            .getInt("fade_in_seconds", 0)

    // 音量从 FADE_START_VOLUME 平滑爬到满音量。用平方曲线：人耳对低音量更敏感，
    // 线性爬升听感上「前半段就已经很大了」，平方能让开头更轻、结尾更快。
    private fun fadeProgress(): Float = if (fadeSeconds <= 0) 1f else
        ((SystemClock.elapsedRealtime() - fadeStartedAt).toFloat() / (fadeSeconds * 1000L)).coerceIn(0f, 1f)

    private fun fadeVolume(ratio: Float) = FADE_START_VOLUME + (1f - FADE_START_VOLUME) * ratio * ratio

    private fun volumeFor(voice: ChorusVoice?): Float {
        val volume = fadeVolume(fadeProgress())
        return voice?.volume(SystemClock.elapsedRealtime() - fadeStartedAt, volume) ?: volume
    }

    private fun startFadeIn(mediaPlayer: MediaPlayer, voice: ChorusVoice?) {
        val runnable = object : Runnable {
            override fun run() {
                // 只给「当前这一轮」的播放器调音：铃声已被换掉/停掉时立刻收手。
                if (player !== mediaPlayer && mediaPlayer !in companions) return
                val volume = volumeFor(voice)
                try {
                    mediaPlayer.setVolume(volume, volume)
                } catch (_: Exception) {
                    return // 播放器已释放
                }
                if (volume < (voice?.gain ?: 1f)) fadeHandler.postDelayed(this, FADE_STEP_MILLIS)
            }
        }
        fadeHandler.postDelayed(runnable, FADE_STEP_MILLIS)
    }

    private fun releaseCompanion(mp: MediaPlayer) {
        if (companions.remove(mp)) mp.release()
    }

    private fun scheduleChorus(app: Context, lead: MediaPlayer) {
        val prefs = nativePrefs(app)
        if (!prefs.chorusEnabled()) return
        val paths = prefs.getString(CHORUS_PATHS, null) ?: return
        for (voice in chorusVoices(paths.lines())) {
            val remaining = voice.delayMillis - (SystemClock.elapsedRealtime() - fadeStartedAt)
            fadeHandler.postDelayed({
                if (player === lead) playCompanion(app, voice)
            }, remaining.coerceAtLeast(0L))
        }
    }

    // 决定本轮响铃的鸟鸣并持久化（若已决定则复用）。在建通知前调用，确保通知能显示正确鸟名。
    fun ensureRingingAsset(context: Context): String {
        interruptedSong = null
        val prefs = nativePrefs(context)
        prefs.getString("ringing_asset", null)?.let { return it }
        val pool = dawnPool(context)
        val lead = pool.random()
        val editor = prefs.edit().putString("ringing_asset", lead).remove(CHORUS_PATHS)
        if (prefs.chorusEnabled()) {
            val species = prefs.getString("sound_species", null)?.let(::JSONObject)
            val paths = chorusPaths(lead, pool, species)
            if (paths.isNotEmpty()) editor.putString(CHORUS_PATHS, paths.joinToString("\n"))
        }
        editor.apply()
        return lead
    }

    fun start(context: Context) {
        cancelRestart()
        val appContext = context.applicationContext
        val assetPath = ensureRingingAsset(appContext)
        val trigger = nativePrefs(appContext).getLong(AlarmControl.LAST_TRIGGER, 0L)
        player?.let {
            if (it.isPlaying) {
                monitor(it, appContext, trigger, canRestart = true)
                return
            }
            releasePlayer(appContext)
        }
        fadeSeconds = fadeInSeconds(appContext)
        fadeStartedAt = SystemClock.elapsedRealtime()
        play(appContext, assetPath, trigger, canRestart = true)
    }

    private fun cancelRestart() {
        restart?.let { fadeHandler.removeCallbacks(it) }
        restart = null
    }

    private fun monitor(mp: MediaPlayer, app: Context, trigger: Long, canRestart: Boolean) {
        fun interrupted(failed: MediaPlayer, serverDied: Boolean) {
            if (player !== failed) return
            releasePlayer(app)
            val prefs = nativePrefs(app)
            fun current() = matchesRingingRound(
                trigger, prefs.getLong(AlarmControl.LAST_TRIGGER, 0L), AlarmControl.ringingAsset(app),
            )
            if (!current()) return
            if (!serverDied || !canRestart) {
                AlarmControl.stopSound(app)
                return
            }
            // 系统媒体服务重启后必须重新创建播放器。只恢复本轮一次，关闭或贪睡会取消。
            val resume = Runnable {
                restart = null
                if (!current()) return@Runnable
                val asset = AlarmControl.ringingAsset(app) ?: return@Runnable
                play(app, asset, trigger, canRestart = false)
                if (player == null) AlarmControl.stopSound(app)
            }
            restart = resume
            fadeHandler.postDelayed(resume, 1000L)
        }
        mp.setOnErrorListener { failed, what, _ ->
            interrupted(failed, what == MediaPlayer.MEDIA_ERROR_SERVER_DIED)
            true
        }
        mp.setOnCompletionListener { interrupted(it, false) }
    }

    private fun playCompanion(app: Context, voice: ChorusVoice) {
        playRecording(app, voice.path, voice) { mp ->
            companions.add(mp)
            mp.setOnErrorListener { failed, _, _ ->
                releaseCompanion(failed)
                true
            }
            mp.setOnCompletionListener(::releaseCompanion)
        }
    }

    private fun play(appContext: Context, assetPath: String, trigger: Long, canRestart: Boolean) {
        playRecording(appContext, assetPath, null) { mediaPlayer ->
            player = mediaPlayer
            appContext.getSystemService(AudioManager::class.java).requestAudioFocus(focus)
            monitor(mediaPlayer, appContext, trigger, canRestart)
        }
    }

    private fun playRecording(
        appContext: Context,
        assetPath: String,
        voice: ChorusVoice?,
        register: (MediaPlayer) -> Unit,
    ) {
        var created: MediaPlayer? = null
        fun startPlayback(action: () -> Unit) {
            try {
                action()
            } catch (_: Exception) {
                // 伴奏独立准备和释放，音频焦点与响铃状态只由主鸟控制。
                if (voice == null) stop(appContext) else created?.let(::releaseCompanion)
            }
        }
        startPlayback {
            val mediaPlayer = MediaPlayer()
            created = mediaPlayer
            register(mediaPlayer)
            mediaPlayer.setAudioAttributes(attributes)
            mediaPlayer.isLooping = true
            try {
                val localFile = File(assetPath)
                if (assetPath.startsWith("/") && localFile.exists()) {
                    // 下载到本机的鸟鸣是普通文件，按文件路径直接播放。
                    mediaPlayer.setDataSource(localFile.absolutePath)
                } else {
                    appContext.assets.openFd(assetPath.removePrefix(BirdAlarmAssets.LEGACY_PREFIX)).use { descriptor ->
                        mediaPlayer.setDataSource(descriptor.fileDescriptor, descriptor.startOffset, descriptor.length)
                    }
                }
            } catch (failure: Exception) {
                if (voice != null) throw failure
                try {
                    val file = File(appContext.createDeviceProtectedStorageContext().cacheDir, assetPath.substringAfterLast('/'))
                    appContext.assets.open(assetPath.removePrefix(BirdAlarmAssets.LEGACY_PREFIX)).use { input ->
                        file.outputStream().use { output -> input.copyTo(output) }
                    }
                    mediaPlayer.setDataSource(file.absolutePath)
                } catch (_: Exception) {
                    val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                        ?: throw IllegalStateException("no playable alarm source")
                    mediaPlayer.setDataSource(appContext, uri)
                }
            }
            fun begin() {
                val initialVolume = volumeFor(voice)
                mediaPlayer.setVolume(initialVolume, initialVolume)
                mediaPlayer.start()
                if (fadeSeconds > 0 || voice != null) startFadeIn(mediaPlayer, voice)
            }
            if (voice == null) {
                mediaPlayer.prepare()
                begin()
                scheduleChorus(appContext, mediaPlayer)
            } else {
                mediaPlayer.setOnPreparedListener { ready ->
                    if (ready in companions) startPlayback(::begin)
                }
                mediaPlayer.prepareAsync()
            }
        }
    }

    private fun releasePlayer(context: Context) {
        fadeHandler.removeCallbacksAndMessages(null)
        companions.forEach { it.release() }
        companions.clear()
        player?.run {
            player = null
            try {
                release()
            } finally {
                // 通知操作传入 Service，必须用申请时的应用级 AudioManager 归还焦点。
                context.applicationContext.getSystemService(AudioManager::class.java).abandonAudioFocusRequest(focus)
            }
        }
    }

    fun stop(context: Context) {
        interruptedSong = null
        cancelRestart()
        releasePlayer(context)
        nativePrefs(context)
            .edit()
            .remove("ringing_asset")
            .remove(CHORUS_PATHS)
            .putBoolean("launch_alarm", false)
            .apply()
    }
}
