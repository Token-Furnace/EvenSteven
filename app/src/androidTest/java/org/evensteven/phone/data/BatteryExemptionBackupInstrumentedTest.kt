package org.evensteven.phone.data

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** #755: "already asked about battery use" belongs to one phone and never travels in a backup. */
class BatteryExemptionBackupInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val before = SettingsRepository(context).checkpoint()
    private val key = SettingsSnapshotMapper.KEY_BATTERY_EXEMPTION_ASKED

    /** Every test starts on a phone that has not asked. */
    @Before
    fun notAskedYet() {
        context.getSharedPreferences("evensteven_settings", 0).edit().remove(key).commit()
        assertFalse(SettingsRepository(context).current.batteryExemptionAsked)
    }

    @After
    fun restore() = before()

    @Test
    fun backup_doesNotCarryTheAnswer() {
        val repository = SettingsRepository(context)
        repository.setBatteryExemptionAsked()
        assertTrue(SettingsRepository(context).current.batteryExemptionAsked)
        assertFalse(repository.exportPrefs(includeSimHandles = true).getJSONObject("settings").has(key))
    }

    @Test
    fun restoredPhone_stillAsks_evenIfTheFileCarriesTheAnswer() {
        val repository = SettingsRepository(context)
        val file = repository.exportPrefs(includeSimHandles = true)
        file.getJSONObject("settings").put(key, JSONObject().put("t", "b").put("v", true))
        assertTrue(repository.restorePrefs(file, keepSimHandles = true))
        assertFalse(repository.current.batteryExemptionAsked)
        assertFalse(SettingsRepository(context).current.batteryExemptionAsked)
    }

    @Test
    fun restoreOnAPhoneThatAsked_doesNotAskAgain() {
        val repository = SettingsRepository(context)
        val file = repository.exportPrefs(includeSimHandles = true)
        repository.setBatteryExemptionAsked()
        assertTrue(repository.restorePrefs(file, keepSimHandles = true))
        assertTrue(repository.current.batteryExemptionAsked)
    }
}
