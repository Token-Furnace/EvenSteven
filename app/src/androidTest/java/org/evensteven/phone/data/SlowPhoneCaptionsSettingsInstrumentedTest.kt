package org.evensteven.phone.data

import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.model.CaptionSpeed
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
            setSlowPhoneCaptions(SlowPhoneCaptions.MY_SIDE_LATER)
            setCaptionSpeed(CaptionSpeed.SLOW, "engine-1")
        }
        val reopened = SettingsRepository(context)
        assertEquals(SlowPhoneCaptions.MY_SIDE_LATER, reopened.slowPhoneCaptions())
        assertEquals(CaptionSpeed.SLOW, reopened.captionSpeed("engine-1"))
        assertEquals(CaptionSpeed.UNKNOWN, reopened.captionSpeed("engine-2"))
    }

    @Test
    fun backup_carriesNeitherConsentNorSpeed() {
        val repository = SettingsRepository(context)
        repository.setSlowPhoneCaptions(SlowPhoneCaptions.MY_SIDE_LATER)
        repository.setCaptionSpeed(CaptionSpeed.FAST, "engine-1")
        val exported = repository.exportPrefs().getJSONObject("settings")
        listOf(
            SettingsSnapshotMapper.KEY_SLOW_PHONE_CAPTIONS,
            SettingsSnapshotMapper.KEY_CAPTION_SPEED,
            SettingsSnapshotMapper.KEY_CAPTION_SPEED_KEY,
        ).forEach { assertFalse(it, exported.has(it)) }
    }
}
