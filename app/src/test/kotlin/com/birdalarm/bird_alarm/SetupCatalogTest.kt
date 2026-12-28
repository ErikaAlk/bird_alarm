package com.birdalarm.bird_alarm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class SetupCatalogTest {
    @Test fun locationMustBeRecentAndAccurateEnoughForRegionalBirds() {
        val limit = java.util.concurrent.TimeUnit.MINUTES.toNanos(15)
        assertTrue(usableBirdLocation(limit, 20_000f))
        assertFalse(usableBirdLocation(limit + 1, 1_000f))
        assertFalse(usableBirdLocation(-1, 1_000f))
        assertFalse(usableBirdLocation(0, 20_001f))
        assertFalse(usableBirdLocation(0, 0f))
        assertFalse(usableBirdLocation(0, Float.NaN))
    }

    @Test fun recordsRefreshOnlyAfterLeavingTheQueriedArea() {
        val cities = parseCities(java.io.File("src/main/assets/data/cities.json").readText())
        fun currentPlace(lat: Double, lng: Double) = currentPlace(lat, lng, cities)
        val lanzhou = currentPlace(36.06, 103.83)
        assertEquals(BirdCity("兰州", 36.1, 103.8), lanzhou)
        assertEquals("西安", currentPlace(34.26, 108.94).name)
        assertEquals("绵阳", currentPlace(31.47, 104.70).name)
        assertEquals("东京", currentPlace(35.68, 139.69).name)
        assertEquals("当前位置", currentPlace(0.0, -140.0).name)
        assertTrue(lanzhou.movedFrom(null))
        assertFalse(currentPlace(36.3, 104.1).movedFrom(lanzhou))
        assertTrue(currentPlace(36.6, 103.8).movedFrom(lanzhou))
        assertTrue(currentPlace(34.3, 108.9).movedFrom(lanzhou))
        assertFalse(BirdCity("", 0.0, 179.9).movedFrom(BirdCity("", 0.0, -179.9)))
    }

    @Test fun checkedRecordingsAreKeptAndMissingOnesExpire() {
        val sound = BirdAlarmAssets.starters[0].copy(id = "xc-1093376", assetPath = null, url = "https://xeno-canto.org/1093376/download")
        val saved = mapOf(sound.sciName to CheckedBird(sound, 1_000), "Clangula hyemalis" to CheckedBird(null, 1_000))
        assertEquals(saved, CheckedBird.fromJson(CheckedBird.toJson(saved)))
        val month = java.util.concurrent.TimeUnit.DAYS.toMillis(30)
        assertFalse(CheckedBird(sound, 0).expired(month * 12))
        assertFalse(CheckedBird(null, 0).expired(month - 1))
        assertTrue(CheckedBird(null, 0).expired(month))
    }

    @Test fun unfinishedDownloadsSurviveARestart() {
        for (saved in listOf(BatchRemaining(listOf("Parus cinereus", "Cuculus canorus"), 1), BatchRemaining(listOf("Parus cinereus"), null))) {
            assertEquals(saved, BatchRemaining.fromJson(saved.toJson()))
        }
    }

    @Test fun firstLaunchUpgradeAndResumptionAreSeparate() {
        assertEquals(SetupStep.Permissions, initialStep(null, false))
        assertEquals(SetupStep.Done, initialStep(null, true))
        for (step in SetupStep.entries) assertEquals(step, initialStep(step.name, true))
    }

    @Test fun availableFilesRequireARecordingIdAndADownloadLink() {
        val page = JSONObject().put("id", 1102893).put("url", "//xeno-canto.org/1102893")
        assertNull(recordingUrl(page))
        assertNull(recordingUrl(page.put("file", JSONObject.NULL)))
        assertNull(recordingUrl(page.put("file", " ")))
        assertNull(recordingUrl(page.put("file", "file:///audio")))
        assertEquals("https://xeno-canto.org/1102893/download", recordingUrl(page.put("file", "//xeno-canto.org/1102893/download")))
        assertNull(recordingUrl(page.put("id", 0)))
    }

    @Test fun residentBirdsAppearOnceAndCurrentMonthComesFirst() {
        val names = BirdAlarmAssets.starters.map { BirdName(it.sciName, it.cnName, it.cnName, it.enName) }
        val calendar = mapOf(6 to setOf(names[0].sci, names[1].sci), 12 to setOf(names[1].sci))
        assertEquals(listOf(names[1], names[0]), localCandidates(names + names, calendar, 12))
        assertTrue(localCandidates(names, emptyMap(), 1).isEmpty())
    }

    @Test fun dailyBirdCannotSelectMissingOrUnverifiedStreamingAudio() {
        val sounds = BirdAlarmAssets.starters.take(3)
        val names = sounds.map { BirdName(it.sciName, it.cnName, it.cnName, it.enName) }
        val missing = sounds[0].copy(assetPath = null, localPath = "/missing", localMissing = true)
        val online = sounds[1].copy(assetPath = null, url = "https://xeno-canto.org/1102893/download")
        val day = LocalDate.of(2026, 12, 28)
        assertNull(pickDailyBird(offlineBirds(names, listOf(missing, online)), day))
        assertEquals(names[2], pickDailyBird(offlineBirds(names, listOf(missing, online, sounds[2])), day))
    }
}
