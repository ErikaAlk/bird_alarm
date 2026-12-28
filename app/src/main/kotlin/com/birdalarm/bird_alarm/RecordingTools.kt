package com.birdalarm.bird_alarm

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.json.JSONObject

// 同评级按录音者的噪声备注和背景物种数排序。未填写背景的记录排在明确无背景的记录之后。
internal fun recordingRank(item: JSONObject): Int {
    val grade = when (item.optString("q").uppercase()) {
        "A" -> 0
        "B" -> 1
        "C" -> 2
        "D" -> 3
        "E" -> 4
        else -> 5
    }
    val background = item.optJSONArray("also")
    val count = if (background == null) 10 else (0 until background.length()).count {
        background.optString(it).isNotBlank()
    }.coerceAtMost(9)
    val noisy = noise.containsMatchIn(item.optString("rmk").replace(quiet, ""))
    return grade * 100 + (if (noisy) 20 else 0) + count
}

private val noise = Regex("""\b(traffic|machinery|aircraft|airplane|wind noise|background noise|noisy|human voices)\b|车流|噪音|噪声""", RegexOption.IGNORE_CASE)

private val quiet = Regex("""\b(?:no|without) (?:background noise|traffic|wind noise|human voices)\b|没有噪音|无噪声""", RegexOption.IGNORE_CASE)

internal fun removeRecordingFiles(removed: List<BirdSound>, retained: List<BirdSound>, dataDir: File): Int {
    val keep = retained.mapNotNull { it.localPath?.let(::File)?.canonicalFile }.toSet()
    val root = dataDir.canonicalFile
    val directories = listOf(File(root, "files/bird_sounds"), File(root, "app_flutter/bird_sounds"))
        .filter { it.canonicalFile == it }
    return removed.filterNot { it.builtIn }.mapNotNull { it.localPath }.distinct().count { path ->
        val file = File(path)
        when {
            Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS) -> false
            !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) -> true
            directories.none { it == file.canonicalFile.parentFile } -> true
            file.canonicalFile in keep -> false
            else -> !file.delete()
        }
    }
}
