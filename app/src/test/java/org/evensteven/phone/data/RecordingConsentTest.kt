package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    // Issue #60 storage helpers: names stay inside the private recordings dir.

    @Test fun recordingFileNameSanitizesCallId() {
        assertEquals("rec-sip_1-42.wav", recordingFileName("sip:1", 42L))
        assertEquals("rec-abc-1.wav", recordingFileName("abc", 1L))
        assertEquals("rec-call-7.wav", recordingFileName("///", 7L))
        assertEquals("rec-call-7.wav", recordingFileName("", 7L))
        // Bounded length: stem capped at 40 chars.
        assertEquals("rec-" + "a".repeat(40) + "-9.wav", recordingFileName("a".repeat(80), 9L))
    }

    @Test fun recordingDeleteTargetConfinesToDirectory() {
        val dir = File("/tmp/es-recordings-test")
        assertNotNull(recordingDeleteTarget(dir, "rec-a-1.wav"))
        assertNull(recordingDeleteTarget(dir, "../rec-a-1.wav"))
        assertNull(recordingDeleteTarget(dir, "sub/rec-a-1.wav"))
        assertNull(recordingDeleteTarget(dir, "..\\rec-a-1.wav"))
        assertNull(recordingDeleteTarget(dir, ".."))
        assertNull(recordingDeleteTarget(dir, ""))
        assertNull(recordingDeleteTarget(dir, "   "))
    }

    @Test fun tapConsentAloneIsNeverRemembered() {
        // The helper is stateless; a per-call tap cannot satisfy the gate
        // without the persisted opt-in, no matter how often it is supplied.
        repeat(3) {
            assertFalse(recordingConsentGiven(persistedConsent = false, explicitTapConsent = true))
        }
    }
}
