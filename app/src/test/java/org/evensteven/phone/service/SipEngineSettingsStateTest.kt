package org.evensteven.phone.service

import org.evensteven.phone.sip.SipEngineKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-level checks for the SIP engine choice state consumed by the settings
 * sheet (issue #47). The coordinator itself needs an Android runtime, so the
 * pure mapping + the safety invariants live here.
 */
class SipEngineSettingsStateTest {

    private val both = setOf(SipEngineKind.LINPHONE, SipEngineKind.BARESIP)

    @Test
    fun requestedParsesPersistedRawValue() {
        assertEquals(
            SipEngineKind.BARESIP,
            SipEngineSettingsState.of(" baresip ", active = null, available = both, error = null).requested
        )
    }

    @Test
    fun absentOrUnknownRawHasNoRequestedKind() {
        assertNull(
            SipEngineSettingsState.of(null, SipEngineKind.LINPHONE, both, null).requested
        )
        assertNull(
            SipEngineSettingsState.of("PJSIP", SipEngineKind.LINPHONE, both, null).requested
        )
    }

    @Test
    fun switchPendingOnlyWhenRequestedDiffersFromRunningEngine() {
        assertFalse(
            SipEngineSettingsState.of(null, SipEngineKind.LINPHONE, both, null).switchPending
        )
        assertFalse(
            SipEngineSettingsState.of("LINPHONE", SipEngineKind.LINPHONE, both, null).switchPending
        )
        assertTrue(
            SipEngineSettingsState.of("BARESIP", SipEngineKind.LINPHONE, both, null).switchPending
        )
        assertFalse(
            "no running engine means nothing to defer",
            SipEngineSettingsState.of("BARESIP", null, both, null).switchPending
        )
    }

    @Test
    fun availableKindsFollowStableEnumOrder() {
        // Enum declaration order (LINPHONE, BARESIP) is stable for the UI;
        // the factory map's Set order is not.
        assertEquals(
            listOf(SipEngineKind.LINPHONE, SipEngineKind.BARESIP),
            SipEngineSettingsState.of(null, null, both, null).available
        )
    }

    @Test
    fun errorIsCarriedVerbatimAndRawValueIsNeverRetained() {
        val state = SipEngineSettingsState.of(
            raw = "SECRET-RAW",
            active = null,
            available = both,
            error = "Selected SIP engine is unavailable in this build."
        )
        assertEquals("Selected SIP engine is unavailable in this build.", state.error)
        assertFalse(state.toString().contains("SECRET-RAW"))
    }
}
