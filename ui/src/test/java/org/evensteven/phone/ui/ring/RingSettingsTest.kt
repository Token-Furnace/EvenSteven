package org.evensteven.phone.ui.ring

import org.evensteven.phone.model.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #844 pure policy: the resolver is the single decision point for every
 * account, so its fallback and "never louder than the system" rules are
 * pinned here without Android.
 */
class RingSettingsTest {

    private val systemUri = "content://settings/system/ringtone"

    private fun resolve(
        settings: AccountRingSettings,
        ringer: RingerMode = RingerMode.NORMAL,
        dnd: InterruptionFilter = InterruptionFilter.ALL,
        vibrator: Boolean = true,
        systemDefault: String? = systemUri,
        customExists: Boolean = true,
    ): RingDecision = RingPolicy.resolve(
        settings = settings,
        environment = RingEnvironment(ringer, dnd, vibrator),
        systemDefaultUri = systemDefault,
        customFileExists = customExists,
    )

    @Test
    fun defaultAccountRingsSystemDefaultTone() {
        val decision = resolve(AccountRingSettings.DEFAULT)
        assertEquals(RingMode.TONE, decision.mode)
        assertEquals(ResolvedTone.UriTone(systemUri), decision.tone)
        assertFalse(decision.vibrate)
        assertFalse(decision.fallbackToDefault)
    }

    @Test
    fun preinstalledTonePlaysItsUri() {
        val tone = RingTone.Preinstalled("content://media/internal/audio/media/42")
        val decision = resolve(AccountRingSettings(tone = tone))
        assertEquals(RingMode.TONE, decision.mode)
        assertEquals(ResolvedTone.UriTone(tone.uri), decision.tone)
    }

    @Test
    fun existingCustomFilePlaysTheFile() {
        val decision = resolve(
            AccountRingSettings(tone = RingTone.Custom("/data/user/0/app/files/ringtones/a.mp3"))
        )
        assertEquals(RingMode.TONE, decision.mode)
        assertEquals(ResolvedTone.FileTone("/data/user/0/app/files/ringtones/a.mp3"), decision.tone)
        assertFalse(decision.fallbackToDefault)
    }

    @Test
    fun missingCustomFileFallsBackToSystemDefaultNeverSilence() {
        val decision = resolve(
            AccountRingSettings(tone = RingTone.Custom("/gone.mp3")),
            customExists = false
        )
        assertTrue(decision.fallbackToDefault)
        assertEquals(ResolvedTone.UriTone(systemUri), decision.tone)
        assertEquals(RingMode.TONE, decision.mode)
    }

    @Test
    fun missingCustomFileWithNoSystemDefaultHasNoToneButStillReportsFallback() {
        val decision = resolve(
            AccountRingSettings(tone = RingTone.Custom("/gone.mp3")),
            systemDefault = null,
            customExists = false
        )
        assertTrue(decision.fallbackToDefault)
        assertNull(decision.tone)
        assertEquals(RingMode.SILENT, decision.mode)
    }

    @Test
    fun silentRemovesTone() {
        val decision = resolve(AccountRingSettings(silent = true))
        assertEquals(RingMode.SILENT, decision.mode)
        assertNull(decision.tone)
        assertFalse(decision.vibrate)
    }

    @Test
    fun silentWithVibrateOnlyVibrates() {
        val decision = resolve(AccountRingSettings(silent = true, vibrate = true))
        assertEquals(RingMode.VIBRATE_ONLY, decision.mode)
        assertNull(decision.tone)
        assertTrue(decision.vibrate)
    }

    @Test
    fun vibrateOnlyForcesVibrationAndNoTone() {
        val decision = resolve(AccountRingSettings(vibrateOnly = true))
        assertEquals(RingMode.VIBRATE_ONLY, decision.mode)
        assertNull(decision.tone)
        assertTrue(decision.vibrate)
    }

    @Test
    fun vibrateAddsToTone() {
        val decision = resolve(AccountRingSettings(vibrate = true))
        assertEquals(RingMode.TONE_VIBRATE, decision.mode)
        assertEquals(ResolvedTone.UriTone(systemUri), decision.tone)
        assertTrue(decision.vibrate)
    }

    @Test
    fun ringerVibrateSuppressesToneButKeepsPolicyVibration() {
        val vibrateOnly = resolve(AccountRingSettings(vibrateOnly = true), ringer = RingerMode.VIBRATE)
        assertEquals(RingMode.VIBRATE_ONLY, vibrateOnly.mode)
        assertTrue(vibrateOnly.vibrate)
    }

    // #844 follow-phone: a Default line must never go silent in the phone's
    // VIBRATE mode. The matrix is pinned here before the resolver change.

    @Test
    fun defaultLineFollowsPhoneRingerMode() {
        val normal = resolve(AccountRingSettings.DEFAULT, ringer = RingerMode.NORMAL)
        assertEquals(RingMode.TONE, normal.mode)
        assertEquals(ResolvedTone.UriTone(systemUri), normal.tone)
        assertFalse(normal.vibrate)

        val vibrate = resolve(AccountRingSettings.DEFAULT, ringer = RingerMode.VIBRATE)
        assertEquals(RingMode.VIBRATE_ONLY, vibrate.mode)
        assertNull(vibrate.tone)
        assertTrue(vibrate.vibrate)

        val silent = resolve(AccountRingSettings.DEFAULT, ringer = RingerMode.SILENT)
        assertEquals(RingMode.SILENT, silent.mode)
        assertNull(silent.tone)
        assertFalse(silent.vibrate)
    }

    @Test
    fun explicitSilentLineStaysSilentInPhoneVibrateMode() {
        val decision = resolve(AccountRingSettings(silent = true), ringer = RingerMode.VIBRATE)
        assertEquals(RingMode.SILENT, decision.mode)
        assertNull(decision.tone)
        assertFalse(decision.vibrate)
    }

    @Test
    fun defaultLineVibrateFlagStillAddsVibrationInNormalMode() {
        val decision = resolve(AccountRingSettings(vibrate = true), ringer = RingerMode.NORMAL)
        assertEquals(RingMode.TONE_VIBRATE, decision.mode)
        assertTrue(decision.vibrate)
    }

    @Test
    fun nonDefaultToneKeepsOldRingerVibrateBehaviour() {
        // Only a Default line follows the phone; a preinstalled/custom tone is
        // still gated by the ringer mode and vibrates per its own flag.
        val plain = resolve(
            AccountRingSettings(tone = RingTone.Preinstalled(systemUri)),
            ringer = RingerMode.VIBRATE,
        )
        assertEquals(RingMode.SILENT, plain.mode)
        assertFalse(plain.vibrate)

        val withFlag = resolve(
            AccountRingSettings(tone = RingTone.Preinstalled(systemUri), vibrate = true),
            ringer = RingerMode.VIBRATE,
        )
        assertEquals(RingMode.VIBRATE_ONLY, withFlag.mode)
        assertTrue(withFlag.vibrate)
    }

    @Test
    fun dndStillWinsOverFollowPhone() {
        val priority = resolve(AccountRingSettings.DEFAULT, ringer = RingerMode.VIBRATE, dnd = InterruptionFilter.PRIORITY)
        assertEquals(RingMode.VIBRATE_ONLY, priority.mode)
        val none = resolve(AccountRingSettings.DEFAULT, ringer = RingerMode.VIBRATE, dnd = InterruptionFilter.NONE)
        assertEquals(RingMode.SILENT, none.mode)
        assertFalse(none.vibrate)
    }

    @Test
    fun ringerSilentSuppressesToneAndVibration() {
        val decision = resolve(AccountRingSettings(vibrateOnly = true), ringer = RingerMode.SILENT)
        assertEquals(RingMode.SILENT, decision.mode)
        assertNull(decision.tone)
        assertFalse(decision.vibrate)
    }

    @Test
    fun dndNoneSuppressesEverything() {
        val decision = resolve(
            AccountRingSettings(tone = RingTone.Custom("/a.mp3"), vibrate = true),
            dnd = InterruptionFilter.NONE
        )
        assertEquals(RingMode.SILENT, decision.mode)
        assertNull(decision.tone)
        assertFalse(decision.vibrate)
    }

    @Test
    fun dndAlarmsSuppressesCallAlert() {
        val decision = resolve(AccountRingSettings(vibrateOnly = true), dnd = InterruptionFilter.ALARMS)
        assertEquals(RingMode.SILENT, decision.mode)
    }

    @Test
    fun dndPriorityStillAllowsCallAlert() {
        val decision = resolve(AccountRingSettings.DEFAULT, dnd = InterruptionFilter.PRIORITY)
        assertEquals(RingMode.TONE, decision.mode)
    }

    @Test
    fun noVibratorSuppressesVibration() {
        val decision = resolve(AccountRingSettings(vibrateOnly = true), vibrator = false)
        assertEquals(RingMode.SILENT, decision.mode)
        assertFalse(decision.vibrate)
    }

    @Test
    fun platformSilencingAppliesToEverySimPolicyAndNeverToSip() {
        val policies = listOf(
            AccountRingSettings.DEFAULT,
            AccountRingSettings(silent = true),
            AccountRingSettings(vibrate = true),
            AccountRingSettings(vibrateOnly = true),
            AccountRingSettings(tone = RingTone.Preinstalled("content://media/x")),
        )
        policies.forEach { policy ->
            assertTrue("policy=$policy", RingPolicy.needsPlatformSilencing(RingTransport.CELLULAR, policy, 33))
        }
        assertFalse(RingPolicy.needsPlatformSilencing(RingTransport.SIP, AccountRingSettings.DEFAULT, 33))
    }

    // --- S25 SIM-ring ownership (#844): EvenStevenInCallService declares
    // IN_CALL_SERVICE_RINGING, so the app rings SIM lines for EVERY policy,
    // the default one included, and Telecom's own ringer is always silenced.

    @Test
    fun simDefaultIsAppOwnedNotDeferredToTelecom() {
        val decision = resolve(AccountRingSettings.DEFAULT)
        assertEquals(RingMode.TONE, decision.mode)
        assertEquals(ResolvedTone.UriTone(systemUri), decision.tone)
        assertTrue(RingPolicy.needsPlatformSilencing(RingTransport.CELLULAR, AccountRingSettings.DEFAULT, 33))
    }

    @Test
    fun platformSilenceRetryScheduleIsBounded() {
        assertEquals(3, RingSilenceRetries.MAX_ATTEMPTS)
        assertEquals(700L, RingSilenceRetries.delayAfter(1))
        assertEquals(1500L, RingSilenceRetries.delayAfter(2))
        assertNull(RingSilenceRetries.delayAfter(3))
    }

    @Test
    fun defaultLineHonoursVibrateWhileRinging() {
        val environment = RingEnvironment(vibrateWhenRinging = true)
        val decision = RingPolicy.resolve(AccountRingSettings.DEFAULT, environment, systemUri, true)
        assertEquals(RingMode.TONE_VIBRATE, decision.mode)
    }

    // --- Priority-only Do Not Disturb (S25, #921): Android reports the ringer
    // as SILENT to apps, so the caller and the user's own mode decide.

    private fun underPriorityDnd(passes: Boolean?, userRinger: RingerMode?) = RingPolicy.resolve(
        AccountRingSettings.DEFAULT,
        RingEnvironment(
            ringerMode = RingerMode.SILENT,
            interruptionFilter = InterruptionFilter.PRIORITY,
            callerPassesDnd = passes,
            userRingerMode = userRinger,
        ),
        systemUri,
        true,
    ).mode

    @Test
    fun callerAllowedThroughDndAlertsByTheUsersOwnRingerMode() {
        assertEquals(RingMode.TONE, underPriorityDnd(true, RingerMode.NORMAL))
        assertEquals(RingMode.VIBRATE_ONLY, underPriorityDnd(true, RingerMode.VIBRATE))
        assertEquals(RingMode.SILENT, underPriorityDnd(true, RingerMode.SILENT))
    }

    @Test
    fun callerNotKnownToPassDndStaysSilent() {
        assertEquals(RingMode.SILENT, underPriorityDnd(false, RingerMode.NORMAL))
        assertEquals(RingMode.SILENT, underPriorityDnd(null, RingerMode.NORMAL))
        assertEquals(RingMode.SILENT, underPriorityDnd(true, null))
    }

    @Test
    fun suppressedCallerIsSilentEvenIfTheReportedRingerIsNormal() {
        val environment = RingEnvironment(
            interruptionFilter = InterruptionFilter.PRIORITY,
            callerPassesDnd = false,
        )
        val settings = AccountRingSettings(vibrate = true)
        assertEquals(RingMode.SILENT, RingPolicy.resolve(settings, environment, systemUri, true).mode)
    }

    @Test
    fun totalSilenceAndAlarmsOnlyBeatAnAllowedCaller() {
        listOf(InterruptionFilter.NONE, InterruptionFilter.ALARMS).forEach { filter ->
            val environment = RingEnvironment(
                interruptionFilter = filter,
                callerPassesDnd = true,
                userRingerMode = RingerMode.NORMAL,
            )
            assertEquals(RingMode.SILENT, RingPolicy.resolve(AccountRingSettings.DEFAULT, environment, systemUri, true).mode)
        }
    }

    @Test
    fun withoutDndTheReportedRingerModeDecides() {
        val environment = RingEnvironment(ringerMode = RingerMode.SILENT, userRingerMode = RingerMode.NORMAL)
        assertEquals(RingMode.SILENT, RingPolicy.resolve(AccountRingSettings.DEFAULT, environment, systemUri, true).mode)
    }

    @Test
    fun beforeAndroid13OnlyDefaultSimLinesAreLeftToThePlatform() {
        val chosen = AccountRingSettings(vibrateOnly = true)
        assertTrue(RingPolicy.leftToPlatform(RingTransport.CELLULAR, AccountRingSettings.DEFAULT, 32))
        assertFalse(RingPolicy.needsPlatformSilencing(RingTransport.CELLULAR, AccountRingSettings.DEFAULT, 32))
        assertFalse(RingPolicy.leftToPlatform(RingTransport.CELLULAR, chosen, 32))
        assertTrue(RingPolicy.needsPlatformSilencing(RingTransport.CELLULAR, chosen, 32))
        assertFalse(RingPolicy.leftToPlatform(RingTransport.CELLULAR, AccountRingSettings.DEFAULT, 33))
        assertFalse(RingPolicy.leftToPlatform(RingTransport.SIP, AccountRingSettings.DEFAULT, 32))
    }

    @Test
    fun callWaitingToneFollowsTheLinesSilence() {
        assertTrue(RingPolicy.playsCallWaitingTone(AccountRingSettings.DEFAULT))
        assertFalse(RingPolicy.playsCallWaitingTone(AccountRingSettings(silent = true)))
        assertFalse(RingPolicy.playsCallWaitingTone(AccountRingSettings(vibrateOnly = true)))
    }

    @Test
    fun aCallEngagesTheUserUnlessThisPhoneParkedIt() {
        val engaged = setOf(CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING, CallPhase.ACTIVE)
        CallPhase.entries.forEach { phase ->
            val expected = when (phase) {
                in engaged -> LineOccupancy.ENGAGED
                CallPhase.ON_HOLD -> LineOccupancy.PARKED
                else -> LineOccupancy.FREE
            }
            assertEquals(phase.name, expected, RingPolicy.occupancy(phase, heldHere = true))
        }
        assertEquals(LineOccupancy.FREE, RingPolicy.occupancy(null, heldHere = false))
        // Held by the far end only: the user is still listening.
        assertEquals(LineOccupancy.ENGAGED, RingPolicy.occupancy(CallPhase.ON_HOLD, heldHere = false))
        // Parked by the app for a SIM call that gave up: the next one must not ring at the ear.
        assertEquals(LineOccupancy.ENGAGED, RingPolicy.occupancy(CallPhase.ON_HOLD, heldHere = true, parkedByApp = true))
    }

    @Test
    fun aParkedCallLetsANewSimCallRingInFull() {
        assertFalse(RingPolicy.isCallWaiting(LineOccupancy.PARKED, wasWaiting = false))
        assertFalse(RingPolicy.isCallWaiting(LineOccupancy.FREE, wasWaiting = true))
        assertTrue(RingPolicy.isCallWaiting(LineOccupancy.ENGAGED, wasWaiting = false))
    }

    @Test
    fun aSipCallParkedByTheArrivingSimCallKeepsItWaiting() {
        assertTrue(RingPolicy.isCallWaiting(LineOccupancy.PARKED, wasWaiting = true))
    }

    @Test
    fun alertLevelFollowsWhatTheCallWouldReallyDo() {
        val default = AccountRingSettings.DEFAULT
        val chosen = AccountRingSettings(tone = RingTone.Preinstalled("content://media/internal/audio/media/7"))
        fun level(settings: AccountRingSettings, environment: RingEnvironment, waiting: Boolean = false, pending: Boolean = false) =
            RingPolicy.alertLevel(settings, environment, waiting, pending)

        assertEquals(2, level(default, RingEnvironment()))
        assertEquals(1, level(AccountRingSettings(vibrateOnly = true), RingEnvironment()))
        assertEquals(0, level(AccountRingSettings(silent = true), RingEnvironment()))
        // Phone on vibrate: a Default line vibrates, a line with a chosen tone does nothing.
        val vibrate = RingEnvironment(ringerMode = RingerMode.VIBRATE)
        assertEquals(1, level(default, vibrate))
        assertEquals(0, level(chosen, vibrate))
        // Priority-only Do Not Disturb: by caller; not known yet counts as let through, a failed question does not.
        val priority = RingEnvironment(
            ringerMode = RingerMode.SILENT,
            interruptionFilter = InterruptionFilter.PRIORITY,
            userRingerMode = RingerMode.NORMAL,
        )
        assertEquals(2, level(default, priority, pending = true))
        assertEquals(0, level(default, priority))
        assertEquals(2, level(default, priority.copy(callerPassesDnd = true)))
        assertEquals(0, level(default, priority.copy(callerPassesDnd = false)))
        // The call-waiting tone depends on the line alone.
        assertEquals(2, level(default, vibrate, waiting = true))
        assertEquals(0, level(AccountRingSettings(vibrateOnly = true), RingEnvironment(), waiting = true))
    }

    @Test
    fun codecRoundTripsEveryToneKind() {
        val cases = listOf(
            AccountRingSettings.DEFAULT,
            AccountRingSettings(tone = RingTone.Preinstalled("content://media/internal/audio/media/7"), vibrate = true),
            AccountRingSettings(tone = RingTone.Custom("/data/user/0/x/files/ringtones/a;b=c.mp3")),
            AccountRingSettings(silent = true),
            AccountRingSettings(vibrateOnly = true),
        )
        cases.forEach { expected ->
            assertEquals(expected, RingSettingsCodec.decode(RingSettingsCodec.encode(expected)))
        }
    }

    @Test
    fun codecFailsOpenToDefault() {
        assertEquals(AccountRingSettings.DEFAULT, RingSettingsCodec.decode(null))
        assertEquals(AccountRingSettings.DEFAULT, RingSettingsCodec.decode("garbage"))
        assertEquals(AccountRingSettings.DEFAULT, RingSettingsCodec.decode("v9;tone=system;silent=1"))
    }

    @Test
    fun accountKeysAreStableAndPrefixed() {
        assertEquals("sip:abc", RingAccountKeys.sip("abc"))
        assertEquals("sim:17", RingAccountKeys.sim(17, 0, "1"))
        assertEquals("sim-slot:1", RingAccountKeys.sim(null, 1, "1"))
        assertEquals("sim-handle:2", RingAccountKeys.sim(null, -1, "2"))
        assertEquals("sim:unknown", RingAccountKeys.sim(null, -1, null))
        assertEquals("sim:unknown", RingAccountKeys.sim(Int.MAX_VALUE, 0, "h"))
        assertEquals("sim:unknown", RingAccountKeys.sim(null, Int.MAX_VALUE, "h"))
        assertEquals("sim:0", RingAccountKeys.sim(0, -1, null))
        assertEquals("sim:1", RingAccountKeys.sim(1, -1, null))
        assertTrue(RingAccountKeys.isSip("sip:abc"))
        assertTrue(RingAccountKeys.isSim("sim:17"))
        assertTrue(RingAccountKeys.isSim("sim-slot:1"))
        assertFalse(RingAccountKeys.isSim("sip:abc"))
    }

    // #878: missed/message notice channel family per line ring setting.

    @Test
    fun noticeDefaultLineKeepsLegacyChannel() {
        assertEquals(NoticeAlert.LEGACY, NoticeChannelPolicy.alertFor(AccountRingSettings.DEFAULT))
        assertEquals(
            NoticeAlert.LEGACY,
            NoticeChannelPolicy.alertFor(AccountRingSettings(tone = RingTone.Preinstalled("content://media/x")))
        )
    }

    @Test
    fun noticeSilentLineUsesSilentChannel() {
        assertEquals(NoticeAlert.SILENT, NoticeChannelPolicy.alertFor(AccountRingSettings(silent = true)))
    }

    @Test
    fun noticeSilentWinsOverVibrateSwitch() {
        // Acceptance of #878: a silent line's notice is shown with neither
        // sound nor vibration, even when the separate vibrate switch is on.
        assertEquals(
            NoticeAlert.SILENT,
            NoticeChannelPolicy.alertFor(AccountRingSettings(silent = true, vibrate = true))
        )
    }

    @Test
    fun noticeVibrateOnlyLineUsesNoSoundVibrateChannel() {
        assertEquals(
            NoticeAlert.VIBRATE,
            NoticeChannelPolicy.alertFor(AccountRingSettings(vibrateOnly = true))
        )
        // The editor keeps silent and vibrate-only exclusive; if both were
        // stored, vibrate-only has the same precedence as in RingPolicy.
        assertEquals(
            NoticeAlert.VIBRATE,
            NoticeChannelPolicy.alertFor(AccountRingSettings(silent = true, vibrateOnly = true))
        )
    }

    @Test
    fun noticePlainVibrateKeepsLegacyChannel() {
        // Legacy channels already vibrate; a vibrate switch alone changes
        // nothing about the notice (personal lines stay exactly as today).
        assertEquals(NoticeAlert.LEGACY, NoticeChannelPolicy.alertFor(AccountRingSettings(vibrate = true)))
    }

    @Test
    fun noticeMissingSettingFailsOpenToLegacy() {
        assertEquals(NoticeAlert.LEGACY, NoticeChannelPolicy.alertFor(null))
        // An unknown account resolves to the repository default.
        assertEquals(NoticeAlert.LEGACY, NoticeChannelPolicy.alertFor(AccountRingSettings.DEFAULT))
    }

    @Test
    fun onlyTheSameSimCallGoingFromTalkingToHeldIsParkedByTheUser() {
        val phases = CallPhase.entries + null
        for (previousId in listOf(null, "sim1", "sim2")) for (before in phases) for (after in phases) {
            for (other in listOf(false, true)) {
                assertEquals(
                    "$previousId $before -> sim1 $after other=$other",
                    previousId == "sim1" && before == CallPhase.ACTIVE && after == CallPhase.ON_HOLD && !other,
                    RingPolicy.userParkedSimCall(previousId, before, "sim1", after, other),
                )
            }
        }
        // SIM2 rang and gave up; SIM1, held all along, is in front again.
        assertFalse(RingPolicy.userParkedSimCall("sim2", CallPhase.INCOMING, "sim1", CallPhase.ON_HOLD, false))
        assertFalse(RingPolicy.userParkedSimCall(null, null, null, null, false))
    }
}
