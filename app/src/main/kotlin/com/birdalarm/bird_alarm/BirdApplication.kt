package com.birdalarm.bird_alarm

import android.app.Application
import android.content.Context
import android.os.UserManager
import click.erikaalk.backup.BackupHooks
import click.erikaalk.backup.CloudBackup
import kotlinx.coroutines.launch
import org.json.JSONObject

internal object BirdBackupHooks : BackupHooks {
    override fun includePreference(name: String, key: String) =
        name != "bird_alarm_native" && key !in LocalLightHistory.localKeys

    override fun exportSecrets(context: Context): JSONObject {
        val prefs = context.getSharedPreferences("bird_alarm_app", Context.MODE_PRIVATE)
        prefs.getString("bird_alarm_alarms", null)?.let { BirdAlarm.listFromJson(it) }
        val raw = prefs.getString("bird_alarm_library", null) ?: return JSONObject()
        return recordingBackupInfo(BirdSound.listFromJson(raw), context.dataDir)
    }

    override fun importSecrets(context: Context, secrets: JSONObject) {
        val prefs = context.getSharedPreferences("bird_alarm_app", Context.MODE_PRIVATE)
        val raw = prefs.getString("bird_alarm_library", null) ?: return
        val sounds = restoreRecordings(BirdSound.listFromJson(raw), context.dataDir, secrets)
        check(prefs.edit().putString("bird_alarm_library", BirdSound.listToJson(sounds)).commit())
    }

    override fun afterFilesRestored(context: Context) = LocalLightHistory.restore(context)
}

class BirdApplication : Application() {
    private var installed = false
    private var started = false

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        if (base.getSystemService(UserManager::class.java).isUserUnlocked) installBackup(base)
    }

    private fun installBackup(context: Context) {
        CloudBackup.install(context, BirdBackupHooks)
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
            Store.scope.launch {
                Store.syncAfterRestore()
                backup.finishRestore()
                LocalLightHistory.observe(this@BirdApplication)
            }
        } else LocalLightHistory.observe(this)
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
