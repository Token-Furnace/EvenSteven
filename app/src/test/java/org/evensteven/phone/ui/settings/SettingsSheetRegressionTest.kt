package org.evensteven.phone.ui.settings

import org.evensteven.phone.data.SimStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.network.EmbeddedTailscaleState
import org.evensteven.phone.network.TailscaleMonitor
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.sipUri
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.model.SignalingProxyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * behavioral regression tests for the settings sheet.
 *
 * Section 1 tests the ACTUAL pure API in
 * `app/src/main/java/org/evensteven/phone/ui/settings/SettingsSectionLogic.kt`
 * (top-level functions in this same package, verified against that file — no
 * assumed names remain):
 * simSubtitle, simEmptyReason, sipDotTone, sipTailnetBadge, sipEncryptionBadge,
 * moveAudioCodecUp/Down, isAudioCodecToggleAllowed, toggleAudioCodecAt,
 * audioCodecPreference(s)ForSave, applySipPreset, filterPortInput, parsePort,
 * portTextAfterTransportSwitch, mediaEncryptionMandatoryAfterSelection,
 * effectiveMediaEncryptionMandatory, effectiveSipDisplayName,
 * isValidSipAccountForm, signalingProxyTypeForSave, signalingProxyPortText,
 * parseSignalingProxyPort, showsTurnRelayFields, turnRelayPortText,
 * parseTurnRelayPort, mediaRelayPolicyForSave, pushPreviewEndpoint,
 * pushSubtitleText, embeddedTailscaleStatusText, sipEngineDefaultKind.
 *
 * Section 2 pins pre-existing JVM-safe helpers the sheet relies on
 * (PushConfigHelper, AudioCodecInfo parse/serialize, SimLineDescriptor /
 * SipAccount label derivations, preset/transport defaults,
 * TailscaleMonitor address checks, ThemeMode names used by ShellPreferences).
 */
class SettingsSheetRegressionTest {

    // -----------------------------------------------------------------------------------------
    // 1a. SIM subtitle / empty reason
    // -----------------------------------------------------------------------------------------

    @Test
    fun simSubtitle_includesSystemPhoneAndSlotWhenAllPresent() {
        assertEquals(
            "Carrier • +15550100 • SIM 2",
            simSubtitle(effectiveLabel = "Work", systemLabel = "Carrier", phoneNumber = "+15550100", slotIndex = 1)
        )
    }

    @Test
    fun simSubtitle_omitsSystemLabelWhenItMatchesEffectiveLabel() {
        assertEquals(
            "+15550100 • SIM 1",
            simSubtitle(effectiveLabel = "Carrier", systemLabel = "Carrier", phoneNumber = "+15550100", slotIndex = 0)
        )
    }

    @Test
    fun simSubtitle_omitsBlankAndWhitespaceSystemLabelAndPhone() {
        assertEquals("555 • SIM 3", simSubtitle("Work", "", "555", slotIndex = 2))
        assertEquals("", simSubtitle("Work", "   ", "   ", slotIndex = -1))
        assertEquals("+15550100", simSubtitle("Work", "", "+15550100", slotIndex = -1))
        assertEquals("Carrier", simSubtitle("", "Carrier", "", slotIndex = -1))
    }

    @Test
    fun simSubtitle_slotMinusOneOmitsSlotAndSlotZeroIsSimOne() {
        assertEquals("Carrier • 555", simSubtitle("Work", "Carrier", "555", slotIndex = -1))
        assertEquals("SIM 1", simSubtitle("Work", "", "", slotIndex = 0))
        assertEquals("SIM 2", simSubtitle("Work", "", "", slotIndex = 1))
    }

    @Test
    fun simSubtitle_allBlankWithNoSlotIsEmptyString() {
        assertEquals("", simSubtitle("", "", "", slotIndex = -1))
        // Effective label alone never leaks into the subtitle.
        assertEquals("", simSubtitle("Work", "Work", "", slotIndex = -1))
    }

    @Test
    fun simEmptyReason_mapsRestrictedUnavailableAndEverythingElse() {
        assertEquals(SimEmptyReason.PERMISSION_REQUIRED, simEmptyReason(SimStatus.RESTRICTED))
        assertEquals(SimEmptyReason.DISCOVERY_UNAVAILABLE, simEmptyReason(SimStatus.UNAVAILABLE))
        assertEquals(SimEmptyReason.NONE_DETECTED, simEmptyReason(SimStatus.EMPTY))
        assertEquals(SimEmptyReason.NONE_DETECTED, simEmptyReason(SimStatus.READY))
    }

    @Test
    fun `role-refusal-shows-approved`() {
        assertEquals(
            SimRoleReadFailure.DEFAULT_DIALER_REQUIRED,
            simRoleReadFailure(hasLines = false, androidRefusedRead = true, isDefaultDialer = false)
        )
        assertEquals(
            SimRoleReadFailure.ANDROID_REFUSED,
            simRoleReadFailure(hasLines = false, androidRefusedRead = true, isDefaultDialer = true)
        )
        assertEquals(
            SimRoleReadFailure.NONE,
            simRoleReadFailure(hasLines = false, androidRefusedRead = false, isDefaultDialer = false)
        )
        assertEquals(
            SimRoleReadFailure.NONE,
            simRoleReadFailure(hasLines = false, androidRefusedRead = false, isDefaultDialer = false)
        )
        assertEquals(
            SimRoleReadFailure.NONE,
            simRoleReadFailure(hasLines = true, androidRefusedRead = true, isDefaultDialer = false)
        )
        // Role is supplied live by the sheet, so after Set default returns it
        // changes from the action state to the approved Android-refusal copy.
        assertEquals(
            SimRoleReadFailure.ANDROID_REFUSED,
            simRoleReadFailure(hasLines = false, androidRefusedRead = true, isDefaultDialer = true)
        )
        val document = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .newDocumentBuilder().parse(java.io.File("src/main/res/values/strings.xml"))
        val nodes = document.getElementsByTagName("string")
        fun text(name: String) = (0 until nodes.length)
            .map { nodes.item(it) }
            .first { it.attributes.getNamedItem("name").nodeValue == name }
            .textContent
        assertEquals("Set default", text("sim_set_default"))
        assertEquals("SIM lines temporarily unavailable", text("sim_discovery_unavailable"))
        assertFalse((0 until nodes.length).map { nodes.item(it) }
            .any { it.attributes.getNamedItem("name").nodeValue == "sim_discovery_denied" })
        assertFalse((0 until nodes.length).map { nodes.item(it) }
            .any { it.attributes.getNamedItem("name").nodeValue == "sim_error_not_returned" })
    }

    @Test
    fun simNotDefaultPhoneApp_copyIsExactAndContainsNoUnapprovedClaim() {
        val resource = java.io.File("src/main/res/values/strings.xml")
        val document = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .newDocumentBuilder().parse(resource)
        val nodes = document.getElementsByTagName("string")
        val text = (0 until nodes.length)
            .map { nodes.item(it) }
            .first { it.attributes.getNamedItem("name").nodeValue == "sim_not_default_phone_app" }
            .textContent
        assertEquals("SIM not shown. EvenSteven is not the default phone app", text)
    }

    // -----------------------------------------------------------------------------------------
    // 1b. SIP card: dot tone, badges
    // -----------------------------------------------------------------------------------------

    @Test
    fun sipDotTone_mapsEveryRegistrationState() {
        assertEquals(SipDotTone.REGISTERED, sipDotTone(RegistrationState.REGISTERED))
        assertEquals(SipDotTone.REGISTERING, sipDotTone(RegistrationState.REGISTERING))
        assertEquals(SipDotTone.ERROR, sipDotTone(RegistrationState.ERROR))
        assertEquals(SipDotTone.UNREGISTERED, sipDotTone(RegistrationState.UNREGISTERED))
    }

    @Test
    fun sipDotTone_nullMissingStatusIsUnregistered() {
        assertEquals(SipDotTone.UNREGISTERED, sipDotTone(null))
    }

    @Test
    fun sipDotTone_disabledAccountWinsOverEveryRegistrationState() {
        // Issue #546: a disabled account is never registered, so its (missing or stale)
        // status must not read as a registration failure.
        val states = listOf(
            RegistrationState.REGISTERED,
            RegistrationState.REGISTERING,
            RegistrationState.ERROR,
            RegistrationState.UNREGISTERED,
            null
        )
        states.forEach { state ->
            assertEquals("state=$state", SipDotTone.DISABLED, sipDotTone(state, enabled = false))
        }
    }

    @Test
    fun sipDotTone_explicitEnabledKeepsRegistrationMapping() {
        assertEquals(SipDotTone.REGISTERED, sipDotTone(RegistrationState.REGISTERED, enabled = true))
        assertEquals(SipDotTone.ERROR, sipDotTone(RegistrationState.ERROR, enabled = true))
        assertEquals(SipDotTone.UNREGISTERED, sipDotTone(null, enabled = true))
    }

    @Test
    fun sipTailnetBadge_embeddedWinsAndPlainDomainGetsTailnet() {
        assertEquals("tsnet", sipTailnetBadge(useEmbeddedTailscale = true, isTailnetDomain = true))
        assertEquals("tsnet", sipTailnetBadge(useEmbeddedTailscale = true, isTailnetDomain = false))
        assertEquals("Tailnet", sipTailnetBadge(useEmbeddedTailscale = false, isTailnetDomain = true))
        assertNull(sipTailnetBadge(useEmbeddedTailscale = false, isTailnetDomain = false))
    }

    @Test
    fun sipEncryptionBadge_noneIsNullOthersUseShortLabel() {
        assertNull(sipEncryptionBadge(SipMediaEncryption.NONE))
        assertEquals("SRTP", sipEncryptionBadge(SipMediaEncryption.SRTP))
        assertEquals("DTLS", sipEncryptionBadge(SipMediaEncryption.DTLS))
        assertEquals("ZRTP", sipEncryptionBadge(SipMediaEncryption.ZRTP))
    }

    @Test
    fun sipBadges_hiddenWhileAccountDisabled() {
        // Issue #546: config badges are muted (hidden) on a disabled account so the card
        // cannot be mistaken for an active registration.
        assertNull(sipTailnetBadge(useEmbeddedTailscale = true, isTailnetDomain = true, enabled = false))
        assertNull(sipTailnetBadge(useEmbeddedTailscale = false, isTailnetDomain = true, enabled = false))
        assertNull(sipEncryptionBadge(SipMediaEncryption.SRTP, enabled = false))
        assertNull(sipEncryptionBadge(SipMediaEncryption.NONE, enabled = false))
        // Enabled accounts keep the existing badges.
        assertEquals("tsnet", sipTailnetBadge(true, true, enabled = true))
        assertEquals("SRTP", sipEncryptionBadge(SipMediaEncryption.SRTP, enabled = true))
    }

    // -----------------------------------------------------------------------------------------
    // 1c. Audio codecs: move / toggle guards / save mapping
    // -----------------------------------------------------------------------------------------

    private fun codec(mime: String, enabled: Boolean = true, clockRate: Int = 8000, channels: Int = 1) =
        AudioCodecInfo(
            key = AudioCodecInfo.keyOf(mime, clockRate, channels),
            mimeType = mime,
            clockRate = clockRate,
            channels = channels,
            enabled = enabled
        )

    private fun threeCodecs(): List<AudioCodecInfo> =
        listOf(codec("OPUS"), codec("AMR"), codec("PCMU"))

    @Test
    fun moveAudioCodecUp_swapsWithPreviousAndStopsAtTop() {
        val codecs = threeCodecs()
        assertEquals(listOf("AMR", "OPUS", "PCMU"), moveAudioCodecUp(codecs, 1).map { it.mimeType })
        assertEquals(listOf("OPUS", "PCMU", "AMR"), moveAudioCodecUp(codecs, 2).map { it.mimeType })
        assertEquals(codecs, moveAudioCodecUp(codecs, 0))
    }

    @Test
    fun moveAudioCodecDown_swapsWithNextAndStopsAtBottom() {
        val codecs = threeCodecs()
        assertEquals(listOf("AMR", "OPUS", "PCMU"), moveAudioCodecDown(codecs, 0).map { it.mimeType })
        assertEquals(listOf("OPUS", "PCMU", "AMR"), moveAudioCodecDown(codecs, 1).map { it.mimeType })
        assertEquals(codecs, moveAudioCodecDown(codecs, 2))
    }

    @Test
    fun moveAudioCodec_outOfBoundsAndEmptyListsAreUnchanged() {
        val codecs = threeCodecs()
        assertEquals(codecs, moveAudioCodecUp(codecs, -1))
        assertEquals(codecs, moveAudioCodecUp(codecs, 3))
        assertEquals(codecs, moveAudioCodecDown(codecs, -1))
        assertEquals(codecs, moveAudioCodecDown(codecs, 3))
        assertEquals(emptyList<AudioCodecInfo>(), moveAudioCodecUp(emptyList(), 0))
        assertEquals(emptyList<AudioCodecInfo>(), moveAudioCodecDown(emptyList(), 0))
        val single = listOf(codec("OPUS"))
        assertEquals(single, moveAudioCodecUp(single, 0))
        assertEquals(single, moveAudioCodecDown(single, 0))
    }

    @Test
    fun moveAndToggleAudioCodec_neverMutateInputList() {
        val input = mutableListOf(codec("OPUS"), codec("AMR", enabled = false), codec("PCMU"))
        val snapshot = input.toList()
        moveAudioCodecUp(input, 2)
        moveAudioCodecDown(input, 0)
        toggleAudioCodecAt(input, 0, checked = false)
        toggleAudioCodecAt(input, 1, checked = true)
        assertEquals(snapshot, input)
    }

    @Test
    fun isAudioCodecToggleAllowed_mandatoryFallbackCanNeverToggle() {
        assertFalse(isAudioCodecToggleAllowed(isMandatoryFallback = true, enabledCount = 5, checked = true))
        assertFalse(isAudioCodecToggleAllowed(isMandatoryFallback = true, enabledCount = 5, checked = false))
        assertFalse(isAudioCodecToggleAllowed(isMandatoryFallback = true, enabledCount = 0, checked = true))
    }

    @Test
    fun isAudioCodecToggleAllowed_lastEnabledCodecCannotBeDisabled() {
        assertFalse(isAudioCodecToggleAllowed(isMandatoryFallback = false, enabledCount = 1, checked = false))
        assertFalse(isAudioCodecToggleAllowed(isMandatoryFallback = false, enabledCount = 0, checked = false))
        assertTrue(isAudioCodecToggleAllowed(isMandatoryFallback = false, enabledCount = 2, checked = false))
        assertTrue(isAudioCodecToggleAllowed(isMandatoryFallback = false, enabledCount = 0, checked = true))
        assertTrue(isAudioCodecToggleAllowed(isMandatoryFallback = false, enabledCount = 1, checked = true))
    }

    @Test
    fun toggleAudioCodecAt_mandatoryCodecIsUnchangedEvenWhenDisabled() {
        val codecs = listOf(codec("OPUS"), codec("PCMU", enabled = true))
        assertEquals(codecs, toggleAudioCodecAt(codecs, 1, checked = false))
        val disabledMandatory = listOf(codec("OPUS"), codec("PCMA", enabled = false))
        assertEquals(disabledMandatory, toggleAudioCodecAt(disabledMandatory, 1, checked = true))
    }

    @Test
    fun toggleAudioCodecAt_cannotDisableTheOnlyEnabledCodec() {
        val codecs = listOf(codec("OPUS", enabled = true), codec("AMR", enabled = false))
        assertEquals(codecs, toggleAudioCodecAt(codecs, 0, checked = false))
        // Enabling another codec first makes disabling OPUS legal again.
        val twoEnabled = toggleAudioCodecAt(codecs, 1, checked = true)
        assertEquals(listOf(true, true), twoEnabled.map { it.enabled })
        assertEquals(listOf(false, true), toggleAudioCodecAt(twoEnabled, 0, checked = false).map { it.enabled })
    }

    @Test
    fun toggleAudioCodecAt_outOfBoundsIndexIsUnchanged() {
        val codecs = threeCodecs()
        assertEquals(codecs, toggleAudioCodecAt(codecs, -1, checked = false))
        assertEquals(codecs, toggleAudioCodecAt(codecs, 3, checked = true))
        assertEquals(emptyList<AudioCodecInfo>(), toggleAudioCodecAt(emptyList(), 0, checked = true))
    }

    @Test
    fun audioCodecPreferencesForSave_forcesMandatoryEnabledAndPreservesOrder() {
        val codecs = listOf(
            codec("OPUS", enabled = false),
            codec("PCMU", enabled = false),
            codec("PCMA", enabled = true),
            codec("AMR", enabled = true)
        )
        assertEquals(
            listOf(
                AudioCodecPreference("OPUS/8000/1", false),
                AudioCodecPreference("PCMU/8000/1", true),
                AudioCodecPreference("PCMA/8000/1", true),
                AudioCodecPreference("AMR/8000/1", true)
            ),
            audioCodecPreferencesForSave(codecs)
        )
        assertEquals(emptyList<AudioCodecPreference>(), audioCodecPreferencesForSave(emptyList()))
        assertEquals(
            AudioCodecPreference("PCMU/8000/1", true),
            audioCodecPreferenceForSave(codec("PCMU", enabled = false))
        )
    }

    // -----------------------------------------------------------------------------------------
    // 1d. SIP editor: preset, port, encryption, validity
    // -----------------------------------------------------------------------------------------

    @Test
    fun applySipPreset_tailscalePresetSetsDomainPortTransportAndEmbedded() {
        val applied = applySipPreset(ProviderPreset.TAILSCALE_PBX, currentDomain = "old.example.com", currentDisplayName = "")
        assertEquals(ProviderPreset.TAILSCALE_PBX, applied.preset)
        assertEquals("pbx.ts.net", applied.domain)
        assertEquals("5060", applied.portText)
        assertEquals(SipTransport.UDP, applied.transport)
        assertTrue(applied.useEmbeddedTailscale)
        assertEquals("Tailscale PBX", applied.displayName)
    }

    @Test
    fun applySipPreset_presetWithoutDefaultDomainKeepsCurrentDomain() {
        val applied = applySipPreset(ProviderPreset.Q_PBX, currentDomain = "my.pbx.local", currentDisplayName = "Mine")
        assertEquals("my.pbx.local", applied.domain)
        assertEquals("5061", applied.portText)
        assertEquals(SipTransport.TLS, applied.transport)
        assertFalse(applied.useEmbeddedTailscale)
        assertEquals("Mine", applied.displayName)
    }

    @Test
    fun applySipPreset_customPresetNeverFillsDisplayNameOrDomain() {
        val applied = applySipPreset(ProviderPreset.CUSTOM, currentDomain = "keep.example.com", currentDisplayName = "")
        assertEquals("keep.example.com", applied.domain)
        assertEquals("", applied.displayName)
        assertEquals("5060", applied.portText)
        assertEquals(SipTransport.UDP, applied.transport)
        assertFalse(applied.useEmbeddedTailscale)
    }

    @Test
    fun applySipPreset_blankDisplayNameFallsBackToBrandUnlessCustom() {
        assertEquals(
            "Linphone.org",
            applySipPreset(ProviderPreset.LINPHONE, currentDomain = "", currentDisplayName = "   ").displayName
        )
        assertEquals(
            "Mine",
            applySipPreset(ProviderPreset.LINPHONE, currentDomain = "", currentDisplayName = "Mine").displayName
        )
        assertEquals(
            "Local PBX / LAN",
            applySipPreset(ProviderPreset.LOCAL_PBX, currentDomain = "", currentDisplayName = "").displayName
        )
    }

    @Test
    fun filterPortInput_keepsOnlyDigits() {
        assertEquals("5060", filterPortInput("50a60"))
        assertEquals("", filterPortInput("abc"))
        assertEquals("", filterPortInput(""))
        assertEquals("5060", filterPortInput(" 5060 "))
        assertEquals("05060", filterPortInput("0-5_060"))
    }

    @Test
    fun parsePort_blankOrNonNumericFallsBackToTransportDefault() {
        assertEquals(5060, parsePort("", SipTransport.UDP))
        assertEquals(5061, parsePort("", SipTransport.TLS))
        assertEquals(5060, parsePort("abc", SipTransport.UDP))
        assertEquals(5061, parsePort("abc", SipTransport.TLS))
        assertEquals(5061, parsePort("not-a-port", 5061))
    }

    @Test
    fun parsePort_zeroAndOverflowAreCoercedIntoValidRange() {
        // Original save path: toIntOrNull()?.coerceIn(1, 65535) ?: default — so "0" becomes 1, not the default.
        assertEquals(1, parsePort("0", SipTransport.UDP))
        assertEquals(1, parsePort("0", 5060))
        assertEquals(65535, parsePort("65536", SipTransport.UDP))
        assertEquals(65535, parsePort("99999", 5061))
        assertEquals(1, parsePort("1", SipTransport.TLS))
        assertEquals(65535, parsePort("65535", SipTransport.TLS))
        assertEquals(5060, parsePort("5060", SipTransport.TLS))
    }

    @Test
    fun portTextAfterTransportSwitch_standardPortsFollowNewTransport() {
        assertEquals("5061", portTextAfterTransportSwitch("5060", SipTransport.TLS))
        assertEquals("5060", portTextAfterTransportSwitch("5061", SipTransport.UDP))
        assertEquals("5060", portTextAfterTransportSwitch("5060", SipTransport.TCP))
        assertEquals("5061", portTextAfterTransportSwitch("5060", 5061))
    }

    @Test
    fun portTextAfterTransportSwitch_customOrBlankPortIsKeptVerbatim() {
        assertEquals("1234", portTextAfterTransportSwitch("1234", SipTransport.TLS))
        assertEquals("5062", portTextAfterTransportSwitch("5062", SipTransport.TLS))
        assertEquals("", portTextAfterTransportSwitch("", SipTransport.TLS))
        assertEquals(" 5060", portTextAfterTransportSwitch(" 5060", SipTransport.TLS))
    }

    @Test
    fun mediaEncryptionMandatoryAfterSelection_noneClearsMandatory() {
        assertFalse(mediaEncryptionMandatoryAfterSelection(SipMediaEncryption.NONE, currentMandatory = true))
        assertFalse(mediaEncryptionMandatoryAfterSelection(SipMediaEncryption.NONE, currentMandatory = false))
        assertTrue(mediaEncryptionMandatoryAfterSelection(SipMediaEncryption.SRTP, currentMandatory = true))
        assertFalse(mediaEncryptionMandatoryAfterSelection(SipMediaEncryption.SRTP, currentMandatory = false))
        assertTrue(mediaEncryptionMandatoryAfterSelection(SipMediaEncryption.DTLS, currentMandatory = true))
    }

    @Test
    fun effectiveMediaEncryptionMandatory_noneNeverCountsAsMandatory() {
        assertFalse(effectiveMediaEncryptionMandatory(mandatory = true, encryption = SipMediaEncryption.NONE))
        assertTrue(effectiveMediaEncryptionMandatory(mandatory = true, encryption = SipMediaEncryption.SRTP))
        assertTrue(effectiveMediaEncryptionMandatory(mandatory = true, encryption = SipMediaEncryption.ZRTP))
        assertFalse(effectiveMediaEncryptionMandatory(mandatory = false, encryption = SipMediaEncryption.SRTP))
        assertFalse(effectiveMediaEncryptionMandatory(mandatory = false, encryption = SipMediaEncryption.NONE))
    }

    @Test
    fun effectiveSipDisplayName_blankDisplayNameFallsBackToTrimmedDomain() {
        assertEquals("Work", effectiveSipDisplayName("  Work  ", "pbx.example.com"))
        assertEquals("pbx.example.com", effectiveSipDisplayName("   ", "  pbx.example.com  "))
        assertEquals("pbx.example.com", effectiveSipDisplayName("", "pbx.example.com"))
        assertEquals("", effectiveSipDisplayName("", ""))
        assertEquals("", effectiveSipDisplayName("   ", "   "))
    }

    @Test
    fun signalingProxySaveMapping_switchAndPortText() {
        assertEquals(
            SignalingProxyType.SOCKS5,
            signalingProxyTypeForSave(enabled = true)
        )
        assertEquals(
            SignalingProxyType.NONE,
            signalingProxyTypeForSave(enabled = false)
        )
        assertEquals("", signalingProxyPortText(null))
        assertEquals("1080", signalingProxyPortText(1080))
        assertNull(parseSignalingProxyPort(""))
        assertNull(parseSignalingProxyPort("   "))
        assertEquals(1080, parseSignalingProxyPort("1080"))
        assertEquals(1081, parseSignalingProxyPort(" 1081 "))
        // Out-of-range digits are kept verbatim so the route refusal names
        // signalingProxyPort instead of the editor clamping the value.
        assertEquals(0, parseSignalingProxyPort("0"))
        assertEquals(99999, parseSignalingProxyPort("99999"))
        assertNull(parseSignalingProxyPort("9999999999"))
    }

    @Test
    fun turnRelayPortTextAndParse_roundTrip() {
        assertEquals("", turnRelayPortText(null))
        assertEquals("3478", turnRelayPortText(3478))
        assertEquals("5349", turnRelayPortText(5349))
        assertNull(parseTurnRelayPort(""))
        assertNull(parseTurnRelayPort("   "))
        assertEquals(3478, parseTurnRelayPort("3478"))
        assertEquals(5349, parseTurnRelayPort(" 5349 "))
        // Out-of-range digits are kept verbatim so the engine refusal names
        // turnRelayPort instead of the editor clamping the value.
        assertEquals(0, parseTurnRelayPort("0"))
        assertEquals(99999, parseTurnRelayPort("99999"))
        assertNull(parseTurnRelayPort("9999999999"))
        // Text -> port -> text round-trips for the editor's digits-only field.
        assertEquals("3478", turnRelayPortText(parseTurnRelayPort(filterPortInput("34a78"))))
        assertEquals("", turnRelayPortText(parseTurnRelayPort("")))
    }

    @Test
    fun showsTurnRelayFields_onlyForRelayOnly() {
        assertTrue(showsTurnRelayFields(MediaRelayPolicy.RELAY_ONLY))
        assertFalse(showsTurnRelayFields(MediaRelayPolicy.OFF))
        assertFalse(showsTurnRelayFields(MediaRelayPolicy.RELAY_PREFERRED))
    }

    @Test
    fun mediaRelayPolicyForSave_isVerbatimNeverDowngraded() {
        MediaRelayPolicy.entries.forEach { policy ->
            assertEquals(policy, mediaRelayPolicyForSave(policy))
        }
    }

    @Test
    fun contributorGate_rule1_storedOffOrNewLine_blocksTurningOn() {
        // Rule 1 (#52/#53/#1634): stored value off (or a new line) — turning the
        // proxy on, or choosing Prefer relay / Relay only, shows the popup and
        // leaves the setting off. No fields appear because the value stays off.
        assertFalse(contributorSettingChangeAllowed(stored = false, requested = true, off = false))
        assertTrue(contributorSettingChangeAllowed(stored = false, requested = false, off = false))

        assertFalse(
            contributorSettingChangeAllowed(
                stored = MediaRelayPolicy.OFF,
                requested = MediaRelayPolicy.RELAY_PREFERRED,
                off = MediaRelayPolicy.OFF
            )
        )
        assertFalse(
            contributorSettingChangeAllowed(
                stored = MediaRelayPolicy.OFF,
                requested = MediaRelayPolicy.RELAY_ONLY,
                off = MediaRelayPolicy.OFF
            )
        )
        assertTrue(
            contributorSettingChangeAllowed(
                stored = MediaRelayPolicy.OFF,
                requested = MediaRelayPolicy.OFF,
                off = MediaRelayPolicy.OFF
            )
        )
    }

    @Test
    fun contributorGate_rule2_storedOn_allowsOffAndStoredOnly() {
        // Rule 2: stored value on — setting/fields show and save as today.
        // Person may turn it off. Going back to the stored value before Save is
        // allowed without popup. Any other relay choice than off or the stored
        // one shows the popup and changes nothing.
        assertTrue(contributorSettingChangeAllowed(stored = true, requested = false, off = false))
        assertTrue(contributorSettingChangeAllowed(stored = true, requested = true, off = false))

        assertTrue(
            contributorSettingChangeAllowed(
                stored = MediaRelayPolicy.RELAY_ONLY,
                requested = MediaRelayPolicy.OFF,
                off = MediaRelayPolicy.OFF
            )
        )
        assertTrue(
            contributorSettingChangeAllowed(
                stored = MediaRelayPolicy.RELAY_ONLY,
                requested = MediaRelayPolicy.RELAY_ONLY,
                off = MediaRelayPolicy.OFF
            )
        )
        assertFalse(
            contributorSettingChangeAllowed(
                stored = MediaRelayPolicy.RELAY_ONLY,
                requested = MediaRelayPolicy.RELAY_PREFERRED,
                off = MediaRelayPolicy.OFF
            )
        )

        assertTrue(
            contributorSettingChangeAllowed(
                stored = MediaRelayPolicy.RELAY_PREFERRED,
                requested = MediaRelayPolicy.OFF,
                off = MediaRelayPolicy.OFF
            )
        )
        assertTrue(
            contributorSettingChangeAllowed(
                stored = MediaRelayPolicy.RELAY_PREFERRED,
                requested = MediaRelayPolicy.RELAY_PREFERRED,
                off = MediaRelayPolicy.OFF
            )
        )
        assertFalse(
            contributorSettingChangeAllowed(
                stored = MediaRelayPolicy.RELAY_PREFERRED,
                requested = MediaRelayPolicy.RELAY_ONLY,
                off = MediaRelayPolicy.OFF
            )
        )
    }

    @Test
    fun contributorGate_rule3_untouchedSaveKeepsEveryCombination() {
        // Rule 3: opening a line and pressing Save without touching these
        // settings changes nothing in them, for every combination of proxy
        // on/off and relay off/prefer/only.
        listOf(false, true).forEach { storedProxy ->
            assertTrue(
                contributorSettingChangeAllowed(stored = storedProxy, requested = storedProxy, off = false)
            )
            // Save mapping preserves the stored choice verbatim.
            val expectedType = if (storedProxy) SignalingProxyType.SOCKS5 else SignalingProxyType.NONE
            assertEquals(expectedType, signalingProxyTypeForSave(storedProxy))
        }
        MediaRelayPolicy.entries.forEach { storedRelay ->
            assertTrue(
                contributorSettingChangeAllowed(
                    stored = storedRelay,
                    requested = storedRelay,
                    off = MediaRelayPolicy.OFF
                )
            )
            assertEquals(storedRelay, mediaRelayPolicyForSave(storedRelay))
        }
    }

    @Test
    fun isValidCallerIdName_rules() {
        // Issue #516/#557: empty valid (no display name), printable ASCII only,
        // <=15 chars (hard cap), no quotes/backslashes/control characters.
        assertTrue(isValidCallerIdName(""))
        assertTrue(isValidCallerIdName("Bugs Bunny"))
        assertTrue(isValidCallerIdName("x".repeat(15)))
        assertTrue(isValidCallerIdName("Alice 123"))
        assertTrue(isValidCallerIdName("A_B-C.D!")) // printable ASCII punctuation ok
        // Non-ASCII rejected (provider-accepted ASCII only).
        assertFalse(isValidCallerIdName("Bügs 🐰"))
        assertFalse(isValidCallerIdName("Bugs🐰"))
        assertFalse(isValidCallerIdName("Café"))
        // Too long.
        assertFalse(isValidCallerIdName("x".repeat(16)))
        assertFalse(isValidCallerIdName("1234567890123456"))
        // Header-breaking / control chars rejected.
        assertFalse(isValidCallerIdName("Bad \"Name\""))
        assertFalse(isValidCallerIdName("Bad\\Name"))
        assertFalse(isValidCallerIdName("Bad\u0007Name"))
        assertFalse(isValidCallerIdName("Line\nBreak"))
    }

    @Test
    fun isValidSipAccountForm_requiresNonBlankUsernameAndDomain() {
        assertTrue(isValidSipAccountForm("101", "pbx.example.com"))
        assertTrue(isValidSipAccountForm(" 101 ", " pbx.example.com "))
        assertFalse(isValidSipAccountForm("", "pbx.example.com"))
        assertFalse(isValidSipAccountForm("101", ""))
        assertFalse(isValidSipAccountForm("   ", "pbx.example.com"))
        assertFalse(isValidSipAccountForm("101", "   "))
        assertFalse(isValidSipAccountForm("", ""))
    }

    // -----------------------------------------------------------------------------------------
    // 1e. Push: preview endpoint + subtitle
    // -----------------------------------------------------------------------------------------

    @Test
    fun pushPreviewEndpoint_unifiedPushReturnsConfiguredEndpointVerbatim() {
        assertEquals(
            "https://up.example.com/abc",
            pushPreviewEndpoint(PushMode.UNIFIED_PUSH, "https://up.example.com/abc", "", "")
        )
        assertEquals(
            "https://up.example.com/abc",
            pushPreviewEndpoint(PushMode.UNIFIED_PUSH, "https://up.example.com/abc", "ntfy.sh", "topic")
        )
        assertEquals("", pushPreviewEndpoint(PushMode.UNIFIED_PUSH, "", "ntfy.sh", "topic"))
    }

    @Test
    fun pushPreviewEndpoint_directNtfyBuildsEndpointFromServerAndTopic() {
        assertEquals(
            "https://ntfy.example.com/mytopic",
            pushPreviewEndpoint(PushMode.DIRECT_NTFY, "ignored", "ntfy.example.com/", "mytopic")
        )
        assertEquals(
            "https://ntfy.example.com/mytopic",
            pushPreviewEndpoint(PushMode.DIRECT_NTFY, "", "https://ntfy.example.com", "my/topic")
        )
    }

    @Test
    fun pushPreviewEndpoint_directNtfyBlankServerOrTopicIsEmpty() {
        assertEquals("", pushPreviewEndpoint(PushMode.DIRECT_NTFY, "", "", "mytopic"))
        assertEquals("", pushPreviewEndpoint(PushMode.DIRECT_NTFY, "", "   ", "mytopic"))
        assertEquals("", pushPreviewEndpoint(PushMode.DIRECT_NTFY, "", "ntfy.sh", ""))
        assertEquals("", pushPreviewEndpoint(PushMode.DIRECT_NTFY, "", "ntfy.sh", "   "))
        assertEquals("", pushPreviewEndpoint(PushMode.DIRECT_NTFY, "", "", ""))
    }

    @Test
    fun pushSubtitleText_disabledWinsOverDetailAndActive() {
        val disabled = pushSubtitleText(pushEnabled = false, pushMode = PushMode.DIRECT_NTFY, statusDetail = "connected")
        assertEquals(PushSubtitleKind.DISABLED, disabled.kind)
        assertNull(disabled.detailText)
        assertEquals(
            PushSubtitleKind.DISABLED,
            pushSubtitleText(pushEnabled = false, pushMode = PushMode.UNIFIED_PUSH, statusDetail = "").kind
        )
    }

    @Test
    fun pushSubtitleText_nonBlankDetailIsPrefixedByMode() {
        val ntfy = pushSubtitleText(pushEnabled = true, pushMode = PushMode.DIRECT_NTFY, statusDetail = "connected")
        assertEquals(PushSubtitleKind.DETAIL, ntfy.kind)
        assertEquals("ntfy • connected", ntfy.detailText)
        val unified = pushSubtitleText(pushEnabled = true, pushMode = PushMode.UNIFIED_PUSH, statusDetail = "registered")
        assertEquals(PushSubtitleKind.DETAIL, unified.kind)
        assertEquals("UnifiedPush • registered", unified.detailText)
    }

    @Test
    fun pushSubtitleText_blankDetailIsPlainActive() {
        val empty = pushSubtitleText(pushEnabled = true, pushMode = PushMode.DIRECT_NTFY, statusDetail = "")
        assertEquals(PushSubtitleKind.ACTIVE, empty.kind)
        assertNull(empty.detailText)
        assertEquals(
            PushSubtitleKind.ACTIVE,
            pushSubtitleText(pushEnabled = true, pushMode = PushMode.UNIFIED_PUSH, statusDetail = "   ").kind
        )
    }

    // -----------------------------------------------------------------------------------------
    // 1f. Embedded Tailscale status text
    // -----------------------------------------------------------------------------------------

    @Test
    fun embeddedTailscaleStatusText_runningUsesEmbeddedIpWithBlankFallback100x() {
        val running = embeddedTailscaleStatusText(
            embeddedEnabled = true,
            state = EmbeddedTailscaleState.RUNNING,
            embeddedTailscaleIp = "100.64.1.2",
            embeddedDetail = "",
            systemVpnPresent = false,
            systemVpnAddress = null
        )
        assertEquals(EmbeddedTailscaleStatusTextKind.CONNECTED, running.kind)
        assertEquals("100.64.1.2", running.argument)
        assertEquals(
            "100.x",
            embeddedTailscaleStatusText(true, EmbeddedTailscaleState.RUNNING, "", "", false, null).argument
        )
        assertEquals(
            "100.x",
            embeddedTailscaleStatusText(true, EmbeddedTailscaleState.RUNNING, "   ", "", false, null).argument
        )
    }

    @Test
    fun embeddedTailscaleStatusText_enabledStartingAndNeedsLoginHaveNoArgument() {
        val starting = embeddedTailscaleStatusText(
            embeddedEnabled = true,
            state = EmbeddedTailscaleState.STARTING,
            embeddedTailscaleIp = "100.64.1.2",
            embeddedDetail = "noise",
            systemVpnPresent = true,
            systemVpnAddress = "100.103.108.83"
        )
        assertEquals(EmbeddedTailscaleStatusTextKind.STARTING, starting.kind)
        assertNull(starting.argument)
        val needsLogin = embeddedTailscaleStatusText(
            embeddedEnabled = true,
            state = EmbeddedTailscaleState.NEEDS_LOGIN,
            embeddedTailscaleIp = "",
            embeddedDetail = "",
            systemVpnPresent = false,
            systemVpnAddress = null
        )
        assertEquals(EmbeddedTailscaleStatusTextKind.NEEDS_LOGIN, needsLogin.kind)
        assertNull(needsLogin.argument)
    }

    @Test
    fun embeddedTailscaleStatusText_restoredSignInPendingNeedsLoginIsCalledOutOnlyForNeedsLogin() {
        // Issue #783: a restored sign-in that the server no longer accepts lands in
        // NEEDS_LOGIN; only then must the "saved sign-in is no longer valid" text show.
        val restored = embeddedTailscaleStatusText(
            embeddedEnabled = true,
            state = EmbeddedTailscaleState.NEEDS_LOGIN,
            embeddedTailscaleIp = "",
            embeddedDetail = "",
            systemVpnPresent = false,
            systemVpnAddress = null,
            restoredSignInInvalid = true
        )
        assertEquals(EmbeddedTailscaleStatusTextKind.NEEDS_LOGIN_RESTORED, restored.kind)
        assertNull(restored.argument)
        // The flag alone never changes other states, and a normal NEEDS_LOGIN stays plain.
        assertEquals(
            EmbeddedTailscaleStatusTextKind.CONNECTED,
            embeddedTailscaleStatusText(
                true, EmbeddedTailscaleState.RUNNING, "100.64.1.2", "", false, null,
                restoredSignInInvalid = true
            ).kind
        )
        assertEquals(
            EmbeddedTailscaleStatusTextKind.OFF,
            embeddedTailscaleStatusText(
                false, EmbeddedTailscaleState.NEEDS_LOGIN, "", "", false, null,
                restoredSignInInvalid = true
            ).kind
        )
    }

    @Test
    fun embeddedTailscaleStatusText_enabledErrorUsesDetailWithBlankFallbackError() {
        val error = embeddedTailscaleStatusText(
            embeddedEnabled = true,
            state = EmbeddedTailscaleState.ERROR,
            embeddedTailscaleIp = "",
            embeddedDetail = "boom",
            systemVpnPresent = false,
            systemVpnAddress = null
        )
        assertEquals(EmbeddedTailscaleStatusTextKind.ERROR, error.kind)
        assertEquals("boom", error.argument)
        assertEquals(
            "error",
            embeddedTailscaleStatusText(true, EmbeddedTailscaleState.ERROR, "", "", false, null).argument
        )
        assertEquals(
            "error",
            embeddedTailscaleStatusText(true, EmbeddedTailscaleState.ERROR, "", "   ", false, null).argument
        )
    }

    @Test
    fun embeddedTailscaleStatusText_enabledStoppedIsStoppedSubtitleNeverSystemAddress() {
        val systemVpn = embeddedTailscaleStatusText(
            embeddedEnabled = true,
            state = EmbeddedTailscaleState.STOPPED,
            embeddedTailscaleIp = "",
            embeddedDetail = "",
            systemVpnPresent = true,
            systemVpnAddress = "100.103.108.83"
        )
        assertEquals(EmbeddedTailscaleStatusTextKind.STOPPED_SUBTITLE, systemVpn.kind)
        assertNull(systemVpn.argument)
        assertFalse(systemVpn.argument == "100.103.108.83")

        val noSystem = embeddedTailscaleStatusText(true, EmbeddedTailscaleState.STOPPED, "", "", false, null)
        assertEquals(EmbeddedTailscaleStatusTextKind.STOPPED_SUBTITLE, noSystem.kind)
        assertNull(noSystem.argument)
    }

    @Test
    fun embeddedTailscaleStatusText_disabledWinsOverEveryEmbeddedStateAndSystemAddress() {
        // Issue #751: switch OFF must never render Connected or carry the
        // SYSTEM VPN address (100.103.x), even when stale node state or a
        // running embedded state is still reported.
        for (state in EmbeddedTailscaleState.values()) {
            val result = embeddedTailscaleStatusText(
                embeddedEnabled = false,
                state = state,
                embeddedTailscaleIp = "100.85.33.8",
                embeddedDetail = "boom",
                systemVpnPresent = true,
                systemVpnAddress = "100.103.108.83"
            )
            assertEquals("state=$state must be OFF with system VPN", EmbeddedTailscaleStatusTextKind.OFF_SYSTEM_VPN, result.kind)
            assertNull("state=$state OFF must not carry any address", result.argument)
            assertFalse(result.kind == EmbeddedTailscaleStatusTextKind.CONNECTED)
        }
    }

    @Test
    fun embeddedTailscaleStatusText_disabledWithoutSystemVpnIsOff() {
        for (state in EmbeddedTailscaleState.values()) {
            val result = embeddedTailscaleStatusText(
                embeddedEnabled = false,
                state = state,
                embeddedTailscaleIp = "100.85.33.8",
                embeddedDetail = "boom",
                systemVpnPresent = false,
                systemVpnAddress = "100.103.108.83"
            )
            assertEquals("state=$state must be OFF without system VPN", EmbeddedTailscaleStatusTextKind.OFF, result.kind)
            assertNull("state=$state OFF must not carry any address", result.argument)
        }
    }

    @Test
    fun embeddedTailscaleStatusText_enabledConnectedIgnoringSystemAddressUsesEmbeddedAddress() {
        val result = embeddedTailscaleStatusText(
            embeddedEnabled = true,
            state = EmbeddedTailscaleState.RUNNING,
            embeddedTailscaleIp = "100.85.33.8",
            embeddedDetail = "",
            systemVpnPresent = true,
            systemVpnAddress = "100.103.108.83"
        )
        assertEquals(EmbeddedTailscaleStatusTextKind.CONNECTED, result.kind)
        assertEquals("100.85.33.8", result.argument)
    }

    @Test
    fun sipEngineDefaultKind_freshInstallPicksBundledDefaultOnlyWhenConstructible() {
        // Fresh install: neither a persisted choice nor a running engine, yet
        // first use constructs the bundled default (the registry absent
        // default). Row selection must mirror exactly that kind, gated by the
        // same availability rule: no default outside the constructible set.
        assertEquals(
            SipEngineKind.LINPHONE,
            sipEngineDefaultKind(setOf(SipEngineKind.LINPHONE, SipEngineKind.BARESIP))
        )
        assertEquals(
            SipEngineKind.LINPHONE,
            sipEngineDefaultKind(setOf(SipEngineKind.LINPHONE))
        )
        assertNull(sipEngineDefaultKind(setOf(SipEngineKind.BARESIP)))
        assertNull(sipEngineDefaultKind(emptySet()))
    }

    // -----------------------------------------------------------------------------------------
    // 2. Pre-existing JVM-safe helpers the sheet depends on
    // -----------------------------------------------------------------------------------------

    @Test
    fun pushConfigHelper_blankServerOrTopicProducesNoEndpoint() {
        assertEquals("", PushConfigHelper.buildDirectNtfyEndpoint("", "topic"))
        assertEquals("", PushConfigHelper.buildDirectNtfyEndpoint("   ", "topic"))
        assertEquals("", PushConfigHelper.buildDirectNtfyEndpoint("ntfy.sh", ""))
        assertEquals("", PushConfigHelper.buildDirectNtfyEndpoint("ntfy.sh", "   "))
        assertEquals("", PushConfigHelper.buildDirectNtfySseUrl("", ""))
        assertEquals("", PushConfigHelper.normalizeNtfyServerUrl("   "))
        assertEquals("", PushConfigHelper.normalizeNtfyServerUrl("ftp://ntfy.example.com"))
        assertEquals("", PushConfigHelper.buildRfc8599ContactUriParams("   "))
    }

    @Test
    fun pushConfigHelper_sanitizeTopicStripsUnsafeCharacters() {
        assertEquals("", PushConfigHelper.sanitizeNtfyTopic("   "))
        assertEquals("", PushConfigHelper.sanitizeNtfyTopic("///???"))
        assertEquals("mytopic", PushConfigHelper.sanitizeNtfyTopic("my/topic?x=1"))
        assertEquals(64, PushConfigHelper.sanitizeNtfyTopic("a".repeat(100)).length)
    }

    @Test
    fun audioCodecInfo_parsePreferencesDropsMalformedAndNonOneFlagsAreDisabled() {
        val parsed = AudioCodecInfo.parsePreferences("OPUS/48000/2=2;badentry;=1;AMR/8000/1=;pcmu/8000/1=1")
        assertEquals(
            listOf(
                AudioCodecPreference("OPUS/48000/2", false),
                AudioCodecPreference("PCMU/8000/1", true)
            ),
            parsed
        )
        assertEquals(emptyList<AudioCodecPreference>(), AudioCodecInfo.parsePreferences(null))
        assertEquals(emptyList<AudioCodecPreference>(), AudioCodecInfo.parsePreferences(""))
        assertEquals("", AudioCodecInfo.serializePreferences(emptyList()))
    }

    @Test
    fun audioCodecInfo_keyOfAndDisplayFormatsHandleCaseAndRates() {
        assertEquals("OPUS/48000/2", AudioCodecInfo.keyOf(" opus ", 48000, 2))
        assertEquals("AMR-WB/16000/1", AudioCodecInfo.keyOf("amr-wb", 16000, 1))
        assertEquals("8 kHz • mono", codec("PCMU", clockRate = 8000, channels = 1).displaySubtitle)
        assertEquals("48 kHz • 2ch", codec("OPUS", clockRate = 48000, channels = 2).displaySubtitle)
        assertEquals("44100 Hz • 2ch", codec("OPUS", clockRate = 44100, channels = 2).displaySubtitle)
        assertEquals("OPUS", codec("opus").displayTitle)
        assertTrue(codec("pcmu").isMandatoryFallback)
        assertTrue(codec("PcMa").isMandatoryFallback)
        assertFalse(codec("opus").isMandatoryFallback)
    }

    @Test
    fun simLineDescriptor_effectiveLabelFallsBackThroughSystemAndSlot() {
        fun sim(slot: Int, system: String, custom: String = "") = SimLineDescriptor(
            id = CallLineId.Sim(packageName = "com.example", componentClassName = "com.example.Sim", handleId = "h$slot", userId = 0),
            slotIndex = slot,
            systemLabel = system,
            customName = custom
        )
        assertEquals("Work", sim(0, "Carrier", custom = "  Work  ").effectiveLabel)
        assertEquals("Carrier", sim(0, "  Carrier  ").effectiveLabel)
        assertEquals("SIM 1", sim(0, "   ").effectiveLabel)
        assertEquals("SIM 2", sim(1, "").effectiveLabel)
        assertEquals("SIM", sim(-1, "   ").effectiveLabel)
    }

    @Test
    fun sipAccount_labelAndAuthUserFallBackWhenBlank() {
        fun account(displayName: String, username: String, domain: String, auth: String = "") = SipAccount(
            displayName = displayName,
            username = username,
            authUsername = auth,
            password = "secret",
            domain = domain
        )
        assertEquals("Desk", account("  Desk  ", "101", "pbx.example.com").effectiveLabel)
        assertEquals("pbx.example.com", account("   ", "101", "pbx.example.com").effectiveLabel)
        assertEquals("101", account("", "101@ignored.example.com", "").effectiveLabel)
        assertEquals("101", account("", " 101@x ", "").cleanUser)
        assertEquals("101", account("", "101", "pbx.example.com").effectiveAuthUser)
        assertEquals("200", account("", "101", "pbx.example.com", auth = " 200 ").effectiveAuthUser)
        assertEquals("sip:101@pbx.example.com", account("", "101", " pbx.example.com ").sipUri)
    }

    @Test
    fun sipTransportAndPresetDefaultsMatchEditorExpectations() {
        assertEquals(5060, SipTransport.UDP.defaultPort)
        assertEquals(5060, SipTransport.TCP.defaultPort)
        assertEquals(5061, SipTransport.TLS.defaultPort)
        assertEquals("TLS", SipTransport.TLS.label)
        assertEquals("pbx.ts.net", ProviderPreset.TAILSCALE_PBX.defaultDomain)
        assertEquals("192.168.1.10", ProviderPreset.LOCAL_PBX.defaultDomain)
        assertEquals("", ProviderPreset.Q_PBX.defaultDomain)
        assertEquals(5061, ProviderPreset.Q_PBX.defaultPort)
        assertEquals(SipTransport.TLS, ProviderPreset.Q_PBX.defaultTransport)
        assertEquals("", ProviderPreset.CUSTOM.defaultDomain)
        assertEquals(5060, ProviderPreset.CUSTOM.defaultPort)
        assertEquals("", SipMediaEncryption.NONE.shortLabel)
    }

    @Test
    fun tailscaleMonitor_addressChecksHandleBoundariesAndBlanks() {
        assertTrue(TailscaleMonitor.isTailscaleIpv4("100.64.0.0"))
        assertTrue(TailscaleMonitor.isTailscaleIpv4("100.127.255.255"))
        assertFalse(TailscaleMonitor.isTailscaleIpv4("100.64.0"))
        assertFalse(TailscaleMonitor.isTailscaleIpv4("100.64.0.-1"))
        assertFalse(TailscaleMonitor.isTailscaleIpv4(""))
        assertTrue(TailscaleMonitor.isTailscaleAddress("sip:101@pbx.ts.net:5060"))
        assertTrue(TailscaleMonitor.isTailscaleAddress("user@100.64.1.1"))
        assertFalse(TailscaleMonitor.isTailscaleAddress("ts.net"))
        assertFalse(TailscaleMonitor.isTailscaleAddress("   "))
    }

    @Test
    fun themeMode_namesAreStableForShellPreferencesStorage() {
        // ShellPreferences persists ThemeMode by name (valueOf), so renames would lose user settings.
        assertEquals(
            listOf("SYSTEM", "LIGHT", "DARK", "OLED_BLACK"),
            ThemeMode.entries.map { it.name }
        )
    }
}
