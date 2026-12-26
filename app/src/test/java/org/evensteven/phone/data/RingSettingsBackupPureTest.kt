package org.evensteven.phone.data

import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.ui.ring.RingSettingsCodec
import org.evensteven.phone.ui.ring.RingTone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #844 audit Gap 3: pure backup/restore branches pin current behaviour.
 * Host-side JVM (no Robolectric in this repo): the Android-bound halves are
 * covered by androidTest SettingsBackupRestoreFlowTest; these pin the pure
 * merge (keepSimEntries, custom-tone-present) and the canRestoreBackup refusal
 * branches without Android. The branches were audited correct; the tests pin
 * them (they fail only if a bug is introduced).
 */
class RingSettingsBackupPureTest {

    private fun entry(encoded: String, customTone: Boolean = false): JSONObject =
        JSONObject().put("ring", encoded).put("customTone", customTone)

    @Test
    fun `canRestoreBackup accepts well-formed entries`() {
        val backup = JSONObject().put("sip:acc-1", entry(RingSettingsCodec.encode(AccountRingSettings(silent = true))))
        assertTrue(RingSettingsRepository.pureCanRestoreBackup(backup))
    }

    @Test
    fun `canRestoreBackup refuses a missing ring field`() {
        val backup = JSONObject().put("sip:acc-1", JSONObject())
        assertFalse(RingSettingsRepository.pureCanRestoreBackup(backup))
    }

    @Test
    fun `canRestoreBackup accepts a leniently-decoded ring value`() {
        // RingSettingsCodec.decode is lenient: an unparsable value resolves to
        // DEFAULT policy instead of throwing, so the backup is readable and
        // the restore falls back to defaults - never a refusal or silence.
        val backup = JSONObject().put("sip:acc-1", entry("v=1;tone=bogus"))
        assertTrue(RingSettingsRepository.pureCanRestoreBackup(backup))
    }

    @Test
    fun `canRestoreBackup accepts blank ring value as default policy`() {
        val backup = JSONObject().put("sip:acc-1", entry(""))
        assertTrue(RingSettingsRepository.pureCanRestoreBackup(backup))
    }

    @Test
    fun `restore keeps SIM handle entries only when asked`() {
        val simKey = RingAccountKeys.sim(null, null, "sim-handle-1")
        val other = "sip:acc-1"
        val stored = mapOf(
            simKey to AccountRingSettings(silent = true),
            other to AccountRingSettings(vibrate = true),
        )
        val backup = JSONObject().put(other, entry(RingSettingsCodec.encode(AccountRingSettings.DEFAULT)))
        val withKeep = RingSettingsRepository.pureRestoreEntries(backup, stored, keepSimEntries = true) { null }
        assertTrue(withKeep.containsKey(simKey))
        val withoutKeep = RingSettingsRepository.pureRestoreEntries(backup, stored, keepSimEntries = false) { null }
        assertFalse(withoutKeep.containsKey(simKey))
        assertEquals(AccountRingSettings.DEFAULT, withoutKeep[other])
    }

    @Test
    fun `restore keeps a present custom tone for a customTone entry`() {
        val key = "sip:acc-1"
        val custom = RingTone.Custom("/files/ringtones/tone.wav")
        val backup = JSONObject().put(key, entry(RingSettingsCodec.encode(AccountRingSettings.DEFAULT), customTone = true))
        val restored = RingSettingsRepository.pureRestoreEntries(backup, emptyMap(), keepSimEntries = false) { custom }
        assertEquals(custom, restored[key]?.tone)
    }

    @Test
    fun `restore without a present custom tone keeps the backup tone`() {
        val key = "sip:acc-1"
        val backup = JSONObject().put(key, entry(RingSettingsCodec.encode(AccountRingSettings.DEFAULT), customTone = true))
        val restored = RingSettingsRepository.pureRestoreEntries(backup, emptyMap(), keepSimEntries = false) { null }
        assertEquals(RingTone.SystemDefault, restored[key]?.tone)
    }
}
