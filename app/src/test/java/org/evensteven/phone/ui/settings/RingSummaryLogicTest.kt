package org.evensteven.phone.ui.settings

import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #844 UI logic: the card summary and the ring editor's switch rules are pure
 * functions, so their precedence and edge cases are pinned here without
 * Compose or Android.
 */
class RingSummaryLogicTest {

    private val preinstalled = RingTone.Preinstalled("content://media/internal/audio/media/7")
    private val custom = RingTone.Custom("/data/user/0/app/files/ringtones/sip_a__tone.mp3")

    @Test
    fun defaultAccountSummarizesAsDefaultWithoutVibrate() {
        val state = ringSummaryState(AccountRingSettings.DEFAULT, customFileExists = true)
        assertEquals(RingSummaryKind.DEFAULT, state.kind)
        assertFalse(state.extraVibrate)
    }

    @Test
    fun preinstalledToneSummarizesAsTone() {
        val state = ringSummaryState(AccountRingSettings(tone = preinstalled), customFileExists = true)
        assertEquals(RingSummaryKind.TONE, state.kind)
    }

    @Test
    fun existingCustomFileSummarizesAsCustom() {
        val state = ringSummaryState(AccountRingSettings(tone = custom), customFileExists = true)
        assertEquals(RingSummaryKind.CUSTOM, state.kind)
    }

    @Test
    fun vanishedCustomFileSummarizesAsMissingNeverAsWorkingCustom() {
        val state = ringSummaryState(AccountRingSettings(tone = custom), customFileExists = false)
        assertEquals(RingSummaryKind.CUSTOM_MISSING, state.kind)
    }

    @Test
    fun silentWithoutVibrateSummarizesAsSilent() {
        val state = ringSummaryState(
            AccountRingSettings(tone = custom, silent = true),
            customFileExists = false
        )
        assertEquals(RingSummaryKind.SILENT, state.kind)
        assertFalse(state.extraVibrate)
    }

    @Test
    fun silentWithVibrateSummarizesAsVibrateOnlyBecauseThatIsWhatRings() {
        val state = ringSummaryState(
            AccountRingSettings(tone = custom, silent = true, vibrate = true),
            customFileExists = false
        )
        assertEquals(RingSummaryKind.VIBRATE_ONLY, state.kind)
        assertFalse(state.extraVibrate)
    }

    @Test
    fun vibrateOnlyWinsOverToneAndVibrateSuffix() {
        val state = ringSummaryState(
            AccountRingSettings(tone = preinstalled, vibrate = true, vibrateOnly = true),
            customFileExists = true
        )
        assertEquals(RingSummaryKind.VIBRATE_ONLY, state.kind)
        assertFalse(state.extraVibrate)
    }

    @Test
    fun vibrateAddsSuffixOnlyOnTopOfATone() {
        assertTrue(
            ringSummaryState(AccountRingSettings(vibrate = true), customFileExists = true).extraVibrate
        )
        assertTrue(
            ringSummaryState(
                AccountRingSettings(tone = preinstalled, vibrate = true),
                customFileExists = true
            ).extraVibrate
        )
        assertFalse(
            ringSummaryState(AccountRingSettings(vibrate = true, silent = true), customFileExists = true)
                .extraVibrate
        )
    }

    @Test
    fun silentAndVibrateOnlyAreMutuallyExclusiveInTheEditor() {
        val silent = RingToggleState(silent = true, vibrate = false, vibrateOnly = false)
            .withToggle(RingToggle.VIBRATE_ONLY, true)
        assertEquals(RingToggleState(silent = false, vibrate = false, vibrateOnly = true), silent)

        val vibrateOnly = RingToggleState(silent = false, vibrate = false, vibrateOnly = true)
            .withToggle(RingToggle.SILENT, true)
        assertEquals(RingToggleState(silent = true, vibrate = false, vibrateOnly = false), vibrateOnly)
    }

    @Test
    fun vibrateOnlyDoesNotOverwriteTheUsersOwnVibrateChoice() {
        val before = RingToggleState(silent = false, vibrate = false, vibrateOnly = false)
        val on = before.withToggle(RingToggle.VIBRATE_ONLY, true)
        assertFalse(on.vibrate)
        val off = on.withToggle(RingToggle.VIBRATE_ONLY, false)
        assertEquals(before, off)

        val userVibrate = RingToggleState(silent = false, vibrate = true, vibrateOnly = false)
        assertEquals(userVibrate, userVibrate.withToggle(RingToggle.VIBRATE_ONLY, true)
            .withToggle(RingToggle.VIBRATE_ONLY, false))
    }

    @Test
    fun togglesRoundTripThroughSettings() {
        val settings = AccountRingSettings(tone = preinstalled, silent = true, vibrate = true)
        assertEquals(settings, RingToggleState.of(settings).toSettings(settings.tone))
        // tone is the caller's choice, switches only own silent/vibrate/vibrateOnly
        assertEquals(
            AccountRingSettings(tone = custom, vibrateOnly = true),
            RingToggleState(silent = false, vibrate = false, vibrateOnly = true).toSettings(custom)
        )
    }
}
