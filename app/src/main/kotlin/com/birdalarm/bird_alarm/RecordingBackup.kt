package com.birdalarm.bird_alarm

import java.io.File
import org.json.JSONObject

private const val MISSING_RECORDINGS = "missing_recordings"

private fun recordingPath(path: String): String {
    val root = if (path.contains("/app_flutter/")) "app_flutter" else "files"
    val relative = path.substringAfter("/$root/", "")
    require(relative.isNotEmpty() && relative.split('/').none { it == ".." }) { "鸟鸣文件路径不受支持" }
    return "$root/$relative"
}

// 与音库一起写入加密清单，恢复时只允许备份前就缺失的那条录音继续缺失。
internal fun recordingBackupInfo(sounds: List<BirdSound>, dataDir: File): JSONObject {
    val missing = JSONObject()
    for (sound in sounds) {
        val relative = recordingPath(sound.localPath ?: continue)
        if (!File(dataDir, relative).exists()) missing.put(sound.id, relative)
    }
    return JSONObject().put(MISSING_RECORDINGS, missing)
}

internal fun restoreRecordings(sounds: List<BirdSound>, dataDir: File, info: JSONObject): List<BirdSound> {
    val missing = info.optJSONObject(MISSING_RECORDINGS)
    return sounds.map { sound ->
        val relative = recordingPath(sound.localPath ?: return@map sound)
        val file = File(dataDir, relative)
        check(file.isFile || missing?.optString(sound.id) == relative) { "备份中的鸟鸣文件不完整" }
        sound.copy(localPath = file.absolutePath)
    }
}
