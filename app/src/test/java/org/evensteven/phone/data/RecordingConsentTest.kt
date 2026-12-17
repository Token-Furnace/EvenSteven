package org.evensteven.phone.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingConsentTest {

    @Test fun consentMatrixRequiresBothPersistedOptInAndTap() {
        assertFalse(recordingConsentGiven(persistedConsent = false, explicitTapConsent = false))
        assertFalse(recordingConsentGiven(persistedConsent = false, explicitTapConsent = true))
        assertFalse(recordingConsentGiven(persistedConsent = true, explicitTapConsent = false))
        assertTrue(recordingConsentGiven(persistedConsent = true, explicitTapConsent = true))
    }

    @Test fun absentPersistedKeyDefaultsToOff() {
        // AppSettings defaults the setting off, and SettingsRepository reads the
        // absent boolean key with the same false default.
        assertFalse(AppSettings().recordingConsentEnabled)
        val persistedConsentFromAbsentKey = false
        assertFalse(recordingConsentGiven(persistedConsentFromAbsentKey, explicitTapConsent = false))
        assertFalse(recordingConsentGiven(persistedConsentFromAbsentKey, explicitTapConsent = true))
    }

    @Test fun tapConsentAloneIsNeverRemembered() {
        // The helper is stateless; a per-call tap cannot satisfy the gate
        // without the persisted opt-in, no matter how often it is supplied.
        repeat(3) {
            assertFalse(recordingConsentGiven(persistedConsent = false, explicitTapConsent = true))
        }
    }
}
