package com.birdalarm.bird_alarm

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DawnSelectionTest {
    @Test fun monthlySpeciesAreSelectedOnceAndAnEmptyMonthKeepsAlarmAudible() {
        val library = listOf("first", "second", "third", "unknown")
        val names = JSONObject().put("first", "Cuculus canorus").put("second", "Cuculus canorus")
            .put("third", "Cuculus micropterus")
        assertTrue(selectSpecies(library, names, setOf("Cuculus canorus")).single() in library.take(2))
        assertEquals(listOf("third"), selectSpecies(library, names, setOf("Cuculus micropterus")))
        assertEquals(library, selectSpecies(library, names, emptySet()))
        assertEquals(library, selectSpecies(library, names, null))
    }

    @Test fun qualityAndInterferenceDetermineOrder() {
        val clear = JSONObject("""{"q":"A","also":[""]}""")
        val mixed = JSONObject("""{"q":"A","also":["Passer montanus"]}""")
        val noisy = JSONObject("""{"q":"A","rmk":"Traffic noise","also":[]}""")
        val lower = JSONObject("""{"q":"B","also":[]}""")
        assertEquals(listOf(clear, mixed, noisy, lower), listOf(lower, noisy, mixed, clear).sortedBy(::recordingRank))
        assertEquals(recordingRank(clear), recordingRank(clear.put("rmk", "No background noise")))
    }

    @Test fun deletingCopiesProtectsSharedFilesAndOriginals() {
        val root = File("build/dawn-test")
        val directory = File(root, "files/bird_sounds").apply { mkdirs() }
        val original = File("src/main/assets/sounds/cuculus_canorus.m4a")
        val file = original.copyTo(File(directory, "copy.m4a"), overwrite = true)
        val sound = BirdSound("local-1", "大杜鹃", "", "", "本地", localPath = file.absolutePath)
        assertEquals(0, removeRecordingFiles(listOf(sound), listOf(sound.copy(id = "local-2")), root))
        assertTrue(file.isFile)
        val outside = original.copyTo(File(directory.parentFile, "original.m4a"), overwrite = true)
        assertEquals(1, removeRecordingFiles(listOf(sound.copy(localPath = outside.path)), emptyList(), root))
        assertTrue(outside.isFile)
        assertEquals(0, removeRecordingFiles(listOf(sound), emptyList(), root))
        assertFalse(file.exists())
        assertEquals(0, removeRecordingFiles(listOf(sound), emptyList(), root))
    }
}
