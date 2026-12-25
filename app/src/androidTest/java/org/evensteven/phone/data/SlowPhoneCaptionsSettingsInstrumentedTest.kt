package org.evensteven.phone.data

import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.CaptionSpeedRecord
import org.evensteven.phone.model.SlowPhoneCaptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** #834: the choice and the speed result survive a restart and stay on this phone. */
class SlowPhoneCaptionsSettingsInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val before = SettingsRepository(context).checkpoint()

    @After
    fun restore() = before()

    @Test
    fun choiceAndSpeed_roundTrip_andAnotherEngineIsCheckedAgain() {
        SettingsRepository(context).run {
            setSlowPhoneCaptions(SlowPhoneCaptions.OTHER_PERSON_ONLY)
            setCaptionSpeed(CaptionSpeedRecord(CaptionSpeed.SLOW, callsBehind = 3), "engine-1")
        }
        val reopened = SettingsRepository(context)
        assertEquals(SlowPhoneCaptions.OTHER_PERSON_ONLY, reopened.slowPhoneCaptions())
        assertEquals(CaptionSpeedRecord(CaptionSpeed.SLOW, callsBehind = 3), reopened.captionSpeed("engine-1"))
        assertEquals(CaptionSpeedRecord(), reopened.captionSpeed("engine-2"))
    }

    @Test
    fun backup_carriesNeitherConsentNorSpeed() {
        val repository = SettingsRepository(context)
        repository.setSlowPhoneCaptions(SlowPhoneCaptions.OTHER_PERSON_ONLY)
        repository.setCaptionSpeed(CaptionSpeedRecord(CaptionSpeed.FAST), "engine-1")
        val exported = repository.exportPrefs(includeSimHandles = true).getJSONObject("settings")
        listOf(
            SettingsSnapshotMapper.KEY_SLOW_PHONE_CAPTIONS,
            SettingsSnapshotMapper.KEY_CAPTION_SPEED,
            SettingsSnapshotMapper.KEY_CAPTION_SPEED_KEY,
            SettingsSnapshotMapper.KEY_CAPTION_CALLS_BEHIND,
        ).forEach { assertFalse(it, exported.has(it)) }
    }
}
