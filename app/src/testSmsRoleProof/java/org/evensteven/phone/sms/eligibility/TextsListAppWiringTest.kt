package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.IncomingSms
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.RoleSnapshot
import org.evensteven.phone.screening.RoleSnapshotSource
import org.evensteven.phone.screening.ScreeningDecision
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.screening.SmsScreeningConfig
import org.evensteven.phone.screening.SmsScreeningCoordinator
import org.evensteven.phone.screening.TextsListAction
import org.evensteven.phone.screening.TextsListChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-SMS23 slice B app-side wiring pins (Texts-channel choices through the
 * carrier-SMS intake/delivery path). Pure host-JVM tests where a seam exists;
 * Android-bound branches are pinned by source checks in
 * TextsListWiringSourcePinTest.
 */
class TextsListAppWiringTest {

    private class FakeSnapshots : RoleSnapshotSource {
        override fun snapshot(nowMs: Long): RoleSnapshot = RoleSnapshot(
            takenAtMs = nowMs,
            sdkInt = 35,
            roleAvailable = true,
            roleHeld = true,
            ownComponentEligible = true,
            screeningPermissionGranted = true,
            smsRoleHeld = true,
        )
    }

    private val enabled = SmsScreeningConfig(enabled = true)
    private val disabled = SmsScreeningConfig(enabled = false)

    private fun coordinator(
        configProvider: () -> SmsScreeningConfig = { enabled },
        clockMs: () -> Long = { 0L },
    ) = SmsScreeningCoordinator(FakeSnapshots(), configProvider, clockMs, budgetMs = 500L)

    private fun sms(
        sender: String? = "+12045550199",
        body: String = "hello",
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ) = IncomingSms(sender, CallerPresentation.ALLOWED, identity, body)

    // ---------- coordinator threading with fake clock ----------

    @Test
    fun coordinatorThreadsMoveToBlockedIntoRejectSpamList() {
        val outcome = coordinator().onIncomingSms(sms(), TextsListAction.MoveToBlocked)
        assertEquals(ScreeningOutcome.Reject(RejectReason.SPAM_LIST), outcome)
    }

    @Test
    fun coordinatorThreadsWarnIntoAllow() {
        val outcome = coordinator().onIncomingSms(sms(), TextsListAction.Warn)
        assertEquals(ScreeningOutcome.AllowWithWarn(), outcome)
    }

    @Test
    fun coordinatorNullActionLegacyTwoArgStillCompilesAndAllows() {
        val outcome = coordinator().onIncomingSms(sms())
        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun masterOffGateBeforeListRuleSpamListUnreachable() {
        val outcome = coordinator(configProvider = { disabled }).onIncomingSms(sms(), TextsListAction.MoveToBlocked)
        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun masterOffGateBeforeListRuleWarnStillAllow() {
        val outcome = coordinator(configProvider = { disabled }).onIncomingSms(sms(), TextsListAction.Warn)
        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun existingRejectNeverWeakenedByListAction() {
        val deny = SmsScreeningConfig(enabled = true, explicitDeny = setOf("+12045550199"))
        val outcome = coordinator(configProvider = { deny }).onIncomingSms(sms(), TextsListAction.MoveToBlocked)
        assertEquals(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY), outcome)
    }

    @Test
    fun savedContactProtectionWinsOverListAction() {
        val outcome = coordinator().onIncomingSms(
            sms(identity = CallerIdentity.Saved("Mom")), TextsListAction.MoveToBlocked,
        )
        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun emergencySenderBypassesListAction() {
        val outcome = coordinator().onIncomingSms(sms(sender = "911"), TextsListAction.MoveToBlocked)
        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun shortcodeSenderIgnoresListAction() {
        val outcome = coordinator().onIncomingSms(sms(sender = "55444"), TextsListAction.MoveToBlocked)
        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun otpBodyIgnoresListAction() {
        val outcome = coordinator().onIncomingSms(sms(body = "your code 123456"), TextsListAction.MoveToBlocked)
        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun deadlineReachedFailsOpenAllowEvenWithListAction() {
        var tick = 0L
        val outcome = coordinator(clockMs = { tick += 600L; tick }).onIncomingSms(
            sms(), TextsListAction.MoveToBlocked,
        )
        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    // ---------- choice resolution (board-aligned keys, fail-open; ONE shared resolver) ----------

    private fun shared(subId: Int, listId: String, values: Map<String, Any?>): TextsListChoice {
        val data = org.evensteven.phone.data.SettingsRepository.resolveTextsChoice(subId, listId, values)
        return TextsListChoice.entries.firstOrNull { it.name == data?.name } ?: TextsListChoice.OFF
    }

    @Test
    fun absentKeysResolveOffFailOpen() {
        assertEquals(TextsListChoice.OFF, shared(1, "list-1", emptyMap()))
    }

    @Test
    fun allLineDefaultWarnAppliesWhenNoPerListOrSim() {
        val all = mapOf("sms_texts_all_default" to "WARN")
        assertEquals(TextsListChoice.WARN, shared(1, "list-1", all))
    }

    @Test
    fun perListBeatsAllLineDefault() {
        val all = mapOf("sms_texts_all_default" to "WARN", "sms_texts_choice_list-1" to "MOVE_TO_BLOCKED")
        assertEquals(TextsListChoice.MOVE_TO_BLOCKED, shared(1, "list-1", all))
    }

    @Test
    fun perListWrongValueFailsOpenOffWithoutFallingThrough() {
        val all = mapOf("sms_texts_all_default" to "WARN", "sms_texts_choice_list-1" to "BANANA")
        assertEquals(TextsListChoice.OFF, shared(1, "list-1", all))
    }

    @Test
    fun simOverrideWinsOverPerList() {
        val all = mapOf("sms_texts_choice_list-1" to "MOVE_TO_BLOCKED", "sms_texts_sim_1_list-1" to "WARN")
        assertEquals(TextsListChoice.WARN, shared(1, "list-1", all))
    }

    @Test
    fun simOverrideWrongValueStopsChainOff() {
        val all = mapOf("sms_texts_choice_list-1" to "MOVE_TO_BLOCKED", "sms_texts_sim_1_list-1" to "OFF")
        assertEquals(TextsListChoice.OFF, shared(1, "list-1", all))
    }

    @Test
    fun simOverrideOffDisablesEveryList() {
        val all = mapOf("sms_texts_choice_list-1" to "MOVE_TO_BLOCKED", "sms_texts_sim_1_list-2" to "OFF")
        assertEquals(TextsListChoice.OFF, shared(1, "list-2", all))
    }

    @Test
    fun wrongTypedValueFailsOpenOff() {
        assertEquals(TextsListChoice.OFF, textsChoiceFrom(12345))
        assertEquals(TextsListChoice.OFF, textsChoiceFrom(null))
        assertEquals(TextsListChoice.OFF, textsChoiceFrom("nope"))
        assertEquals(TextsListChoice.WARN, textsChoiceFrom("WARN"))
    }

    @Test
    fun wrongTypedStoredValueNeverCrashesSharedResolver() {
        val all = mapOf(
            "sms_texts_choice_list-9" to 1,
            "sms_texts_all_default" to true,
            "sms_texts_sim_1_list-9" to 7L,
        )
        assertEquals(TextsListChoice.OFF, shared(1, "list-9", all))
        assertEquals(TextsListChoice.OFF, shared(1, "other", all))
    }

    @Test
    fun callTogglesDoNotEnableTextsChoices() {
        // screening_* call keys alone: every Texts resolution stays OFF.
        val all = mapOf(
            "screening_enabled" to true,
            "screening_reject_unknown" to true,
            "screening_explicit_deny" to "+15550001111",
        )
        assertEquals(TextsListChoice.OFF, shared(1, "list-1", all))
        assertEquals(TextsListChoice.OFF, shared(1, "list-2", all))
    }

    // ---------- WARN notice gate: single source = decideSms AllowWarn (immunity inside) ----------

    private fun warnDecision(sender: String?, body: String): ScreeningDecision =
        ScreeningRules.decideSms(
            IncomingSms(sender, CallerPresentation.ALLOWED, CallerIdentity.Unsaved, body),
            SmsScreeningConfig(enabled = true),
            TextsListAction.Warn,
        )

    @Test
    fun noticeGateAllowsNormalSender() {
        assertEquals(ScreeningDecision.AllowWarn(), warnDecision("+12045550199", "hello there"))
    }

    @Test
    fun noticeGateSkipsShortcodeFiveDigits() {
        assertEquals(ScreeningDecision.AllowRing, warnDecision("55444", "hello"))
        assertEquals(ScreeningDecision.AllowRing, warnDecision("+15544", "hello"))
    }

    @Test
    fun noticeGateSkipsNumberlessSender() {
        assertEquals(ScreeningDecision.AllowRing, warnDecision("", "hello"))
        assertEquals(ScreeningDecision.AllowRing, warnDecision(null, "hello"))
    }

    @Test
    fun noticeGateSkipsEmergencyDigits() {
        assertEquals(ScreeningDecision.AllowRing, warnDecision("911", "hello"))
        assertEquals(ScreeningDecision.AllowRing, warnDecision("+1911", "hello"))
        assertEquals(ScreeningDecision.AllowRing, warnDecision("0112", "hello"))
    }

    @Test
    fun noticeGateSkipsOtpLikeBodies() {
        assertEquals(ScreeningDecision.AllowRing, warnDecision("+12045550199", "your verification 482913"))
        assertEquals(ScreeningDecision.AllowRing, warnDecision("+12045550199", "code: 1234"))
        assertEquals(ScreeningDecision.AllowRing, warnDecision("+12045550199", "123456 code"))
        assertEquals(ScreeningDecision.AllowRing, warnDecision("+12045550199", "OTP 88123"))
        assertEquals(ScreeningDecision.AllowWarn(), warnDecision("+12045550199", "plain message without codes"))
        assertEquals(ScreeningDecision.AllowWarn(), warnDecision("+12045550199", "call me at 555"))
    }
}
