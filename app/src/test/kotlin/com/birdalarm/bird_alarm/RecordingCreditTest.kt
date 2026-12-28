package com.birdalarm.bird_alarm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingCreditTest {
    @Test fun builtInLicensesMatchRecordingPages() {
        val noDerivatives = setOf("1034127", "1041519", "1086676", "1088985")
        val sounds = BirdAlarmAssets.starters
        assertEquals(10, sounds.map { it.credit?.sourceUrl }.distinct().size)
        for (sound in sounds) {
            val id = sound.source.substringAfter('#')
            val credit = requireNotNull(sound.credit)
            assertTrue(credit.recordist.isNotBlank())
            assertEquals("https://xeno-canto.org/$id", credit.sourceUrl)
            assertEquals(if (id in noDerivatives) "CC BY-NC-ND 4.0" else "CC BY-NC-SA 4.0", credit.licenseName)
        }
    }

    @Test fun xenoLinksAndAttributionSurviveSavingAndRestoring() {
        val item = JSONObject()
            .put("rec", "Bo Shunqi 薄顺奇")
            .put("url", "//xeno-canto.org/1101770")
            .put("lic", "//creativecommons.org/licenses/by-nc-sa/4.0/")
        val credit = recordingCredit(item)
        val sound = BirdAlarmAssets.starters.first()
        assertEquals(sound.credit, credit)
        val saved = sound.copy(id = "xc-1101770-local", assetPath = null, credit = credit)
        assertEquals(saved, BirdSound.savedLibrary(BirdSound.listToJson(listOf(saved))).single())
    }

    @Test fun oldRecordingKeepsOnlyKnownDataUntilEdited() {
        val sound = BirdSound.fromJson(JSONObject().put("id", "xc-1034127-local"))
        assertNull(sound.credit)
        assertEquals(RecordingCredit("", "https://xeno-canto.org/1034127", ""), sound.displayCredit())
        assertEquals(sound.displayCredit(), recordingCredit(JSONObject().put("id", 1034127)))
        assertNull(recordingCredit(JSONObject()))
        val edited = sound.copy(credit = BirdAlarmAssets.starters.first { it.cnName == "中华鹧鸪" }.credit)
        assertEquals(edited, BirdSound.fromJson(edited.toJson()))
    }
}
