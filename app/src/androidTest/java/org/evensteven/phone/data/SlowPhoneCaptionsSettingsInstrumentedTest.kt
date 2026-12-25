package org.evensteven.phone.data

import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.model.SlowPhoneCaptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** #834: the choice survives a restart and stays on this phone. */
class SlowPhoneCaptionsSettingsInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val before = SettingsRepository(context).checkpoint()

    @After
    fun restore() = before()

    @Test
    fun choice_roundTrip() {
        SettingsRepository(context).run {
            setSlowPhoneCaptions(SlowPhoneCaptions.OTHER_PERSON_ONLY)
        }
        val reopened = SettingsRepository(context)
        assertEquals(SlowPhoneCaptions.OTHER_PERSON_ONLY, reopened.slowPhoneCaptions())
    }

    @Test
    fun backup_doesNotCarryTheChoice() {
        val repository = SettingsRepository(context)
        repository.setSlowPhoneCaptions(SlowPhoneCaptions.OTHER_PERSON_ONLY)
        val exported = repository.exportPrefs(includeSimHandles = true).getJSONObject("settings")
        assertFalse(exported.has(SettingsSnapshotMapper.KEY_SLOW_PHONE_CAPTIONS))
    }
}
