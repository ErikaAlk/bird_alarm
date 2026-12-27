package com.birdalarm.bird_alarm

import org.junit.Assert.assertEquals
import org.junit.Test

/** 响铃抽鸟：下载的鸟鸣读不到（重启后还没解锁）时只从内置的里抽，不能抽到它再退成系统铃声。 */
class RingPoolTest {
    @Test
    fun `音库保留同名录音并阻止重复和内置编号覆盖文件`() {
        val first = BirdSound("local-1", "清晨", "", "", "用户上传")
        val second = first.copy(id = "local-2")
        val sounds = listOf(first, second)
        assertEquals(sounds, BirdSound.savedLibrary(BirdSound.listToJson(sounds)))
        for (records in listOf(listOf(first, first), listOf(first.copy(id = " ")), BirdAlarmAssets.starters.take(1))) {
            val raw = BirdSound.listToJson(records)
            assertEquals(records, BirdSound.listFromJson(raw))
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { BirdSound.savedLibrary(raw) }
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BirdSound.savedLibrary("""[{"id":null}]""")
        }
    }

    @Test
    fun `备份前录音路径变成目录时可以在空目录恢复缺失条目`() {
        val root = java.io.File("build/recording-directory-test").apply { mkdirs() }
        val source = java.io.File(root, "source/files/bird_sounds/bird.m4a").apply { mkdirs() }
        assertEquals(true, source.isDirectory)
        val destination = java.io.File(root, "restored").apply { mkdirs() }
        val sounds = listOf(BirdSound("local-bird", "鸟鸣", "", "", "用户上传", localPath = "/data/user/0/app/files/bird_sounds/bird.m4a"))
        val info = recordingBackupInfo(sounds, java.io.File(root, "source"))
        val restored = restoreRecordings(sounds, destination, info).single()
        assertEquals(true, restored.checkLocalFile().localMissing)
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            restoreRecordings(sounds, destination, org.json.JSONObject())
        }
    }

    @Test
    fun `备份前已经缺失的录音保留条目且仍检查其他录音的完整性`() {
        val root = java.io.File("build/recording-backup-test").apply { mkdirs() }
        val source = java.io.File("src/main/assets/sounds/cuculus_canorus.m4a")
        val file = source.copyTo(java.io.File(root, "files/bird_sounds/recording.m4a"), overwrite = true)
        val present = BirdSound("local-a", "大杜鹃", "", "", "本地", localPath = "/data/user/10/app/files/bird_sounds/recording.m4a")
        val missing = present.copy(id = "local-b", localPath = "/data/user/10/app/app_flutter/bird_sounds/missing.m4a")
        val sounds = listOf(present, missing)
        val info = org.json.JSONObject(recordingBackupInfo(sounds, root).toString())
        val restored = restoreRecordings(sounds, root, info).map { it.checkLocalFile() }
        assertEquals(file.absolutePath, restored.first().localPath)
        assertEquals(false, restored.first().localMissing)
        assertEquals(true, restored.last().localMissing)
        assertEquals(missing.id, restored.last().id)
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            restoreRecordings(sounds, root, org.json.JSONObject())
        }
        check(file.delete())
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            restoreRecordings(sounds, root, info)
        }
    }

    @Test
    fun `新进程清理遗留录音且同进程的其他任务不受影响`() {
        val cache = java.io.File("build/audio-work-test").apply { mkdirs() }
        val recording = java.io.File("src/main/assets/sounds/cuculus_canorus.m4a")
        val workspace = AudioWorkspace(cache)
        val first = java.io.File.createTempFile("import-", ".part", workspace.directory())
        recording.copyTo(first, overwrite = true)
        val second = java.io.File.createTempFile("source-", ".mp3", workspace.directory())
        assertEquals(recording.length(), first.length())
        val other = java.io.File.createTempFile("other-", ".part", cache)
        try {
            val next = AudioWorkspace(cache)
            assertEquals(first.parentFile, next.directory())
            assertEquals(false, first.exists())
            assertEquals(false, second.exists())
            assertEquals(true, other.exists())
        } finally {
            other.delete()
        }
    }

    @Test
    fun `创建转码目标失败也会清理原始音频`() {
        val directory = java.io.File("build/audio-source-test").apply { mkdirs() }
        val recording = java.io.File("src/main/assets/sounds/cuculus_canorus.m4a")
        lateinit var source: java.io.File
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            withAudioSource(directory) { file ->
                source = file
                recording.copyTo(file, overwrite = true)
                assertEquals(recording.length(), file.length())
                java.io.File.createTempFile("recording-", ".m4a", file)
            }
        }
        assertEquals(false, source.exists())
    }

    @Test
    fun `丢失的录音保留路径且不会继续提供试听`() {
        val original = BirdSound("xc-1-local", "大杜鹃", "", "", "下载", localPath = "/no/such/dir/xc-1.m4a")
        val missing = original.checkLocalFile()
        assertEquals(false, missing.playable)
        assertEquals(true, missing.localMissing)
        assertEquals(null, missing.nativeRef)
        assertEquals(original, BirdSound.fromJson(missing.toJson()))
        val real = java.io.File("src/main/assets/sounds/cuculus_canorus.m4a")
        val restored = missing.copy(localPath = real.absolutePath).checkLocalFile()
        assertEquals(true, restored.playable)
        assertEquals(real.absolutePath, restored.nativeRef)
        assertEquals(false, restored.localMissing)
    }

    @Test
    fun `目录不能当作本机录音`() {
        org.junit.Assert.assertTrue(java.io.File("/").isDirectory)
        assertEquals(listOf(starter), ringablePool("$starter\n/"))
    }

    private val downloaded = java.io.File("src/main/assets/sounds/cuculus_canorus.m4a").absolutePath
    private val starter = "sounds/parus_cinereus.m4a"

    @Test
    fun `录音被截断后响铃和试听均排除该文件并保留其他录音`() {
        val file = java.io.File("build/truncated-audio-test/local.m4a")
        val source = java.io.File(downloaded)
        source.copyTo(file, overwrite = true)
        val sound = BirdSound("local-1", "杜鹃", "", "", "用户上传", localPath = file.absolutePath, localBytes = file.length())
        val saved = BirdSound.savedLibrary(BirdSound.listToJson(listOf(sound))).single()
        assertEquals(sound, saved)
        val pool = "$starter\n${file.absolutePath}"
        val sizes = org.json.JSONObject().put(file.absolutePath, file.length())
        assertEquals(listOf(starter, file.absolutePath), ringablePool(pool, sizes))
        source.inputStream().use { file.writeBytes(it.readNBytes(96)) }
        assertEquals(false, saved.checkLocalFile().playable)
        assertEquals(listOf(starter), ringablePool(pool, sizes))
        source.copyTo(file, overwrite = true)
        assertEquals(true, saved.checkLocalFile().playable)
        assertEquals(listOf(starter, file.absolutePath), ringablePool(pool, sizes))
    }

    @Test
    fun `解锁后下载的和内置的都能抽`() {
        assertEquals(listOf(starter, downloaded), ringablePool("$starter\n$downloaded"))
    }

    @Test
    fun `本机文件不可读时保留内置鸟鸣`() {
        assertEquals(listOf(starter), ringablePool("$starter\n/no/such/dir/xc-1.m4a"))
    }

    @Test
    fun `只剩下载的且读不到时退回内置`() {
        assertEquals(BirdAlarmAssets.sounds, ringablePool("/no/such/dir/xc-1.m4a"))
    }

    @Test
    fun `没下发音库时用内置`() {
        assertEquals(BirdAlarmAssets.sounds, ringablePool(null))
        assertEquals(BirdAlarmAssets.sounds, ringablePool(""))
    }
}
