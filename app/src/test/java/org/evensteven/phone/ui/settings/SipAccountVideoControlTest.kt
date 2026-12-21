package org.evensteven.phone.ui.settings

import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.sip.VideoCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750 Part B slice 3: pure presentation matrix of the SIP account
 * editor's video control. Same shape as [SipAccountTailnetDefaultsTest]:
 * host unit tests over top-level pure functions in SettingsSectionLogic.kt.
 *
 * Rules:
 * - UNSUPPORTED (new or existing, stored true or false) -> info button
 *   only (no checkbox) and save always forces videoEnabled = false.
 * - UNKNOWN new -> checkbox OFF (legacy in-memory SipAccount default true
 *   is NOT the new-account editor default).
 * - UNKNOWN existing -> checkbox with the stored value.
 * - SUPPORTED new -> checkbox ON; SUPPORTED existing -> stored value.
 */
class SipAccountVideoControlTest {

    @Test
    fun unsupportedAlwaysShowsInfoOnlyAndSavesFalse() {
        for (isNew in listOf(true, false)) {
            for (stored in listOf(true, false)) {
                val p = sipVideoControlPresentation(
                    capability = VideoCapability.UNSUPPORTED,
                    isNewAccount = isNew,
                    storedVideoEnabled = stored
                )
                assertFalse("new=$isNew stored=$stored must hide checkbox", p.showCheckbox)
                assertTrue("new=$isNew stored=$stored must show info button", p.showInfoButton)
                assertFalse("new=$isNew stored=$stored must not keep a checked checkbox", p.checkboxChecked)
                assertFalse("new=$isNew stored=$stored must save false", p.savedVideoEnabled)
            }
        }
    }

    @Test
    fun unknownNewAccountDefaultsOff() {
        // Even when the caller passes the in-memory SipAccount default true,
        // a NEW account on an UNKNOWN provider must present and save OFF.
        val p = sipVideoControlPresentation(
            capability = VideoCapability.UNKNOWN,
            isNewAccount = true,
            storedVideoEnabled = true
        )
        assertTrue(p.showCheckbox)
        assertFalse(p.showInfoButton)
        assertFalse(p.checkboxChecked)
        assertFalse(p.savedVideoEnabled)
    }

    @Test
    fun unknownExistingAccountKeepsStoredValue() {
        val on = sipVideoControlPresentation(
            capability = VideoCapability.UNKNOWN,
            isNewAccount = false,
            storedVideoEnabled = true
        )
        assertTrue(on.showCheckbox)
        assertFalse(on.showInfoButton)
        assertTrue(on.checkboxChecked)
        assertTrue(on.savedVideoEnabled)

        val off = sipVideoControlPresentation(
            capability = VideoCapability.UNKNOWN,
            isNewAccount = false,
            storedVideoEnabled = false
        )
        assertTrue(off.showCheckbox)
        assertFalse(off.showInfoButton)
        assertFalse(off.checkboxChecked)
        assertFalse(off.savedVideoEnabled)
    }

    @Test
    fun supportedNewAccountDefaultsOn() {
        val p = sipVideoControlPresentation(
            capability = VideoCapability.SUPPORTED,
            isNewAccount = true,
            storedVideoEnabled = false
        )
        assertTrue(p.showCheckbox)
        assertFalse(p.showInfoButton)
        assertTrue(p.checkboxChecked)
        assertTrue(p.savedVideoEnabled)
    }

    @Test
    fun supportedExistingAccountKeepsStoredValue() {
        val off = sipVideoControlPresentation(
            capability = VideoCapability.SUPPORTED,
            isNewAccount = false,
            storedVideoEnabled = false
        )
        assertTrue(off.showCheckbox)
        assertFalse(off.showInfoButton)
        assertFalse(off.checkboxChecked)
        assertFalse(off.savedVideoEnabled)

        val on = sipVideoControlPresentation(
            capability = VideoCapability.SUPPORTED,
            isNewAccount = false,
            storedVideoEnabled = true
        )
        assertTrue(on.showCheckbox)
        assertTrue(on.checkboxChecked)
        assertTrue(on.savedVideoEnabled)
    }

    @Test
    fun newAccountDefaultFollowsCapability() {
        assertFalse(defaultVideoEnabledForNewAccount(VideoCapability.UNSUPPORTED))
        assertFalse(defaultVideoEnabledForNewAccount(VideoCapability.UNKNOWN))
        assertTrue(defaultVideoEnabledForNewAccount(VideoCapability.SUPPORTED))
    }

    @Test
    fun presetApplicationSeedsNewAccountVideoDefault() {
        // Only voip.ms is recorded UNSUPPORTED today; every other preset is
        // UNKNOWN (no SUPPORTED provider recorded yet), so both default OFF.
        assertFalse(applySipPreset(ProviderPreset.VOIP_MS, "", "").videoEnabledDefault)
        assertFalse(applySipPreset(ProviderPreset.LOCAL_PBX, "", "").videoEnabledDefault)
        assertFalse(applySipPreset(ProviderPreset.LINPHONE, "", "").videoEnabledDefault)
        // Domain-less presets keep the current domain, so its capability rules.
        assertFalse(
            applySipPreset(ProviderPreset.Q_PBX, "atlanta1.voip.ms", "").videoEnabledDefault
        )
        assertFalse(
            applySipPreset(ProviderPreset.Q_PBX, "pbx.example.com", "").videoEnabledDefault
        )
    }

    @Test
    fun unsupportedProviderDisplayNameComesFromDomainWithGenericFallback() {
        assertEquals("VoIP.ms", unsupportedVideoProviderName("voip.ms"))
        assertEquals("VoIP.ms", unsupportedVideoProviderName("sip://atlanta1.voip.ms:5061"))
        assertEquals("VoIP.ms", unsupportedVideoProviderName("ATLANTA1.VOIP.MS"))
        assertNull(unsupportedVideoProviderName("sip.example.com"))
        assertNull(unsupportedVideoProviderName(""))
        assertNull(unsupportedVideoProviderName(null))
    }

    @Test
    fun recordedAnswerUsesSipEndReasonDisplayForm() {
        assertEquals("488 Not Acceptable Here", recordedVideoRejectionAnswer())
    }
}
