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
    private var interruptedAsset: String? = null

    fun onProcessStart(context: Context) {
        val prefs = nativePrefs(context)
        interruptedAsset = prefs.getString("ringing_asset", null)
        prefs.edit().remove("ringing_asset").remove("launch_alarm").apply()
    }

    fun restoreInterrupted(context: Context): Boolean {
        val asset = interruptedAsset ?: return false
        interruptedAsset = null
        val prefs = nativePrefs(context)
        if (prefs.getLong(AlarmSoundService.SNOOZE_UNTIL, 0L) != 0L || prefs.contains("ringing_asset")) return false
        prefs.edit().putString("ringing_asset", asset).apply()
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
    private var fadeRunnable: Runnable? = null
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

    private fun startFadeIn(mediaPlayer: MediaPlayer) {
        cancelFade()
        val runnable = object : Runnable {
            override fun run() {
                // 只给「当前这一轮」的播放器调音：铃声已被换掉/停掉时立刻收手。
                if (player !== mediaPlayer) return
                val ratio = fadeProgress()
                val volume = fadeVolume(ratio)
                try {
                    mediaPlayer.setVolume(volume, volume)
                } catch (_: Exception) {
                    return // 播放器已释放
                }
                if (ratio < 1f) fadeHandler.postDelayed(this, FADE_STEP_MILLIS)
            }
        }
        fadeRunnable = runnable
        fadeHandler.postDelayed(runnable, FADE_STEP_MILLIS)
    }

    private fun cancelFade() {
        fadeRunnable?.let { fadeHandler.removeCallbacks(it) }
        fadeRunnable = null
    }

    // 决定本轮响铃的鸟鸣并持久化（若已决定则复用）。在建通知前调用，确保通知能显示正确鸟名。
    fun ensureRingingAsset(context: Context): String {
        interruptedAsset = null
        val prefs = nativePrefs(context)
        prefs.getString("ringing_asset", null)?.let { return it }
        return ringablePool(context).random().also {
            prefs.edit().putString("ringing_asset", it).apply()
        }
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

    private fun play(appContext: Context, assetPath: String, trigger: Long, canRestart: Boolean) {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            val mediaPlayer = MediaPlayer()
            player = mediaPlayer
            audioManager.requestAudioFocus(focus)
            monitor(mediaPlayer, appContext, trigger, canRestart)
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
            } catch (_: Exception) {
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
            // 渐响开着就从很轻开始、随后爬到满音量；关着则维持原来「一上来就最大声」的行为。
            val initialVolume = fadeVolume(fadeProgress())
            mediaPlayer.setVolume(initialVolume, initialVolume)
            mediaPlayer.prepare()
            mediaPlayer.start()
            if (fadeSeconds > 0) startFadeIn(mediaPlayer)
        } catch (_: Exception) {
            // 启动失败时释放本轮资源，服务销毁时可能已有下一轮响铃，不能留到那时再清理。
            stop(appContext)
        }
    }

    private fun releasePlayer(context: Context) {
        cancelFade()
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
        interruptedAsset = null
        cancelRestart()
        releasePlayer(context)
        nativePrefs(context)
            .edit()
            .remove("ringing_asset")
            .putBoolean("launch_alarm", false)
            .apply()
    }
}
