package com.birdalarm.bird_alarm

import android.app.Application
import android.content.Context
import android.os.UserManager
import click.erikaalk.backup.BackupHooks
import click.erikaalk.backup.CloudBackup
import java.io.File
import kotlinx.coroutines.launch

class BirdApplication : Application() {
    private var installed = false
    private var started = false

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        if (base.getSystemService(UserManager::class.java).isUserUnlocked) installBackup(base)
    }

    private fun installBackup(context: Context) {
        CloudBackup.install(context, object : BackupHooks {
            override fun includePreference(name: String, key: String) =
                name != "bird_alarm_native" && key != Store.KEY_UNLINK && key != Store.KEY_UNLINK_RETRY && key != Store.KEY_DIRECT

            override fun afterFilesRestored(context: Context) {
                val prefs = context.getSharedPreferences("bird_alarm_app", MODE_PRIVATE)
                val raw = prefs.getString("bird_alarm_library", null)
                if (raw != null) {
                    val sounds = BirdSound.listFromJson(raw).map { sound ->
                        val path = sound.localPath
                        if (path == null) sound else {
                            val root = if (path.contains("/app_flutter/")) "app_flutter" else "files"
                            val relative = path.substringAfter("/$root/", "")
                            require(relative.isNotEmpty() && relative.split('/').none { it == ".." }) { "鸟鸣文件路径不受支持" }
                            val file = File(context.dataDir, "$root/$relative")
                            check(file.isFile) { "备份中的鸟鸣文件不完整" }
                            sound.copy(localPath = file.absolutePath)
                        }
                    }
                    check(prefs.edit().putString("bird_alarm_library", BirdSound.listToJson(sounds)).commit())
                }
            }
        })
        installed = true
    }

    fun initializeBackup() {
        check(getSystemService(UserManager::class.java).isUserUnlocked) { "云端备份需要首次解锁后初始化" }
        if (!installed) installBackup(baseContext)
        val backup = CloudBackup.current()
        if (backup.isRecoveryProcess || started) return
        backup.start()
        started = true
        if (backup.wasRestored || backup.wasCancelled) {
            if (backup.wasRestored) {
                AlarmControl.cancel(this)
                nativePrefs(this).edit().remove("skip_trigger_at").remove(AlarmControl.SKIPPED)
                    .remove(AlarmControl.SKIPPED_IDS).remove(AlarmControl.SKIPPED_LOCAL).apply()
            }
            Store.init(this, syncOnStart = false)
            Store.scope.launch { Store.syncAfterRestore(); backup.finishRestore() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 普通冷启动不显示无声响铃页。仅在系统重建响铃服务时取回上次播放的鸟鸣。
        if (!installed || !CloudBackup.current().isRecoveryProcess) {
            NativeAlarmPlayer.onProcessStart(this)
            if (installed) DownloadNotifier.clearInterrupted(this)
        }
        if (getSystemService(UserManager::class.java).isUserUnlocked) initializeBackup()
    }
}
