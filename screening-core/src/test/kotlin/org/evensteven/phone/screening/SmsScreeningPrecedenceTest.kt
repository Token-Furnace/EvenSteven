package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SMS screening precedence tests (Issue #448).
 * Tests cover exact/NANP canonical matching, allow-vs-deny precedence,
 * blocked messages kept visible in blocked folder, non-blocked messages
 * unaffected, and no impact on call screening.
 *
 * Mirrors ScreeningPrecedenceTest.kt layout and APIs.
 */
class SmsScreeningPrecedenceTest {

    private class FakeSnapshots : RoleSnapshotSource {
        override fun snapshot(nowMs: Long): RoleSnapshot = RoleSnapshot(
            takenAtMs = nowMs,
            sdkInt = 35,
            roleAvailable = true,
            roleHeld = true,
            ownComponentEligible = true,
            screeningPermissionGranted = true,
            smsRoleHeld = true
        )
    }

    private val enabled = SmsScreeningConfig(enabled = true)

    private fun sms(
        sender: String? = "+12045550199",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
        body: String = "",
    ) = IncomingSms(sender, presentation, identity, body)

    private fun coordinator(
        configProvider: () -> SmsScreeningConfig = { enabled },
    ) = SmsScreeningCoordinator(FakeSnapshots(), configProvider, { 0L }, budgetMs = 500)

    private fun coordinator(config: SmsScreeningConfig) = coordinator { config }

    @Test
    fun recentsBlockAppliesToSimTextsWithBothScreeningSwitchesOff() {
        val blockedNumber = "+12045550199"
        val callRules = ScreeningConfig(enabled = false, explicitDeny = setOf(blockedNumber))
        val cfg = SmsScreeningConfig(enabled = false).withSharedCallScreeningLists(callRules)
        val receiver = coordinator(cfg)
        for (sender in listOf("(204) 555-0199", "+12045550199")) {
            val text = sms(sender = sender, identity = CallerIdentity.Saved("Contact")).copy(homeCountry = "CA")
            assertEquals(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY), receiver.onIncomingSms(text))
            assertEquals(ScreeningOutcome.Allow, receiver.onIncomingSms(text.copy(afterEmergencyCall = true)))
        }
        for (sender in listOf("2045550123", "+12045550123")) {
            assertEquals(ScreeningOutcome.Allow, receiver.onIncomingSms(sms(sender = sender).copy(homeCountry = "CA")))
        }
        val afterUnblock = coordinator(SmsScreeningConfig(enabled = false))
        assertEquals(ScreeningOutcome.Allow, afterUnblock.onIncomingSms(sms(sender = blockedNumber)))
    }

    // ---------- Case 2: NANP canonical matching (trunk vs carrier) ----------
    @Test
    fun deny_10digit_blocks_carrier_11digit() {
        // Device-proven S25 leg: deny 5199144202 blocks 15199144202
        // via canonicalNumber() that strips leading +1
        val cfg = enabled.copy(explicitDeny = setOf("5199144202"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(cfg).onIncomingSms(sms(sender = "+15199144202"))
        )
    }

    // ---------- Case 3: bidirectional NANP matching ----------
    @Test
    fun deny_11digit_blocks_trunk_10digit_and_vice_versa() {
        // deny 2045550199 blocks +12045550199 and vice versa
        val deny10 = enabled.copy(explicitDeny = setOf("2045550199"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(deny10).onIncomingSms(sms(sender = "+12045550199"))
        )

        val deny11 = enabled.copy(explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(deny11).onIncomingSms(sms(sender = "2045550199"))
        )
    }

    // ---------- Case 4: non-NANP unchanged ----------
    @Test
    fun non_NANP_deny_does_not_block_bare_digits() {
        // deny +442071234567 does NOT block bare 2071234567 (non-NANP)
        val cfg = enabled.copy(explicitDeny = setOf("+442071234567"))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "2071234567"))
        )
    }

    // ---------- Case 5: deny wins over allow ----------
    @Test
    fun deny_wins_over_allow_on_same_number() {
        val cfg = enabled.copy(
            explicitDeny = setOf("+12045550199"),
            explicitAllow = setOf("+12045550199"),
        )
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(cfg).onIncomingSms(sms())
        )
    }

    // ---------- Case 6: explicit allow rings despite rejectUnknown ----------
    @Test
    fun explicit_allow_rings_despite_rejectUnknown() {
        val cfg = enabled.copy(
            rejectUnknown = true,
            explicitAllow = setOf("+12045550199"),
        )
        assertEquals(ScreeningOutcome.Allow, coordinator(cfg).onIncomingSms(sms()))
    }

    // ---------- Case 7: keyword rule silent-rejects unsaved ----------
    @Test
    fun keyword_rule_silent_rejects_unsaved_sender() {
        // decideSms matches keyword patterns against the message BODY as a
        // case-sensitive substring, never the sender digits.
        val cfg = enabled.copy(
            rejectUnknown = false,
            keywordRules = setOf("555|silent_reject")
        )
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.UNKNOWN),
            coordinator(cfg).onIncomingSms(sms(sender = "5551234567", body = "hello 555 world"))
        )
    }

    // ---------- Case 7b: keyword matches BODY, not sender digits ----------
    @Test
    fun keywordMatchesBodyNotSenderDigits() {
        val cfg = enabled.copy(keywordRules = setOf("555|silent_reject"))
        // Sender digits carry the pattern but the body does not: no match.
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "5551234567", body = "plain hello"))
        )
        // Body carries the pattern but the sender digits do not: match fires.
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.UNKNOWN),
            coordinator(cfg).onIncomingSms(sms(sender = "2071234567", body = "my code 555 now"))
        )
        // Case-sensitive substring: a different-case body does not match.
        val cfgWord = enabled.copy(keywordRules = setOf("HELP|silent_reject"))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfgWord).onIncomingSms(sms(sender = "2071234567", body = "help me now"))
        )
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.UNKNOWN),
            coordinator(cfgWord).onIncomingSms(sms(sender = "2071234567", body = "HELP me now"))
        )
    }

    // ---------- Case 8: keyword action reject_to_folder stores row ----------
    @Test
    fun keyword_reject_to_folder_is_reject_with_deny_reason() {
        val cfg = enabled.copy(keywordRules = setOf("555|reject_to_folder"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(cfg).onIncomingSms(sms(sender = "5551234567", body = "bank 555 alert"))
        )
    }

    // ---------- Case 9: per-number deny/allow outranks keyword ----------
    @Test
    fun per_number_deny_outranks_keyword_match() {
        val cfg = enabled.copy(
            explicitDeny = setOf("5551234567"),
            keywordRules = setOf("555|silent_reject")
        )
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(cfg).onIncomingSms(sms(sender = "5551234567", presentation = CallerPresentation.ALLOWED))
        )
    }

    // ---------- Case 9b: explicit allow outranks keyword (HOLD #498) ----------
    @Test
    fun per_number_allow_outranks_keyword_match() {
        val cfg = enabled.copy(
            explicitAllow = setOf("5551234567"),
            keywordRules = setOf("555|silent_reject")
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "5551234567", presentation = CallerPresentation.ALLOWED))
        )
        // NANP-canonical allow form also wins over the keyword.
        val cfgNanp = enabled.copy(
            explicitAllow = setOf("5551234567"),
            keywordRules = setOf("555|reject_to_folder")
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfgNanp).onIncomingSms(sms(sender = "+15551234567", presentation = CallerPresentation.ALLOWED))
        )
    }

    // ---------- Case 10: emergency bypasses all rules ----------
    @Test
    fun emergency_sender_bypasses_all_sms_rules() {
        val cfg = enabled.copy(
            explicitDeny = setOf("911"),
            rejectUnknown = true,
            keywordRules = setOf("OTP|silent_reject")
        )
        // 911 should allow despite being in deny list
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "911"))
        )
    }

    // ---------- Case 10b: emergency dialing forms bypass ALL blocking ----------
    @Test
    fun emergencyForms_bypassAllBlocking() {
        val cfg = enabled.copy(
            explicitDeny = setOf("911", "112", "999", "000"),
            rejectUnknown = true,
            rejectWithheld = true,
            foreignPrefixes = setOf("+1", "44"),
            keywordRules = setOf("OTP|silent_reject", "911|reject_to_folder"),
        )
        val forms = listOf(
            "911", "+911", "0911", "+1911", "1911",
            "112", "+112", "0112", "+1112",
            "999", "+999", "0999", "+1999",
            "000", "+000",
        )
        for (form in forms) {
            assertEquals(
                "emergency form $form must bypass all blocking",
                ScreeningOutcome.Allow,
                coordinator(cfg).onIncomingSms(
                    sms(sender = form, presentation = CallerPresentation.WITHHELD, body = "OTP 911 help")
                ),
            )
        }
    }

    // ---------- Case 10c: emergency beats withheld opt-in ----------
    @Test
    fun emergency_beats_withheld_opt_in() {
        val cfg = enabled.copy(rejectWithheld = true, rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(
                sms(sender = "+1911", presentation = CallerPresentation.WITHHELD)
            ),
        )
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.WITHHELD),
            coordinator(cfg).onIncomingSms(
                sms(sender = "+12045550199", presentation = CallerPresentation.WITHHELD)
            ),
        )
    }

    // ---------- Case 10d: longer numbers starting with a core do not bypass ----------
    @Test
    fun emergencyOnlyExactCoreForms_bypass() {
        val cfg = enabled.copy(rejectUnknown = true, explicitDeny = setOf("9115550199"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(cfg).onIncomingSms(sms(sender = "9115550199")),
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "911")),
        )
    }

    // ---------- Case 11: 5-digit short-code bypasses keyword ----------
    @Test
    fun short_code_sender_bypasses_keyword_rules() {
        val cfg = enabled.copy(
            keywordRules = setOf("FRAGMENT|silent_reject")
        )
        // Short codes bypass keyword, so allow despite keyword match
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "12345"))
        )
    }

    // ---------- Case 12: withheld presentation opt-in reject ----------
    @Test
    fun withheld_opt_in_rejects_withheld() {
        val cfg = enabled.copy(rejectWithheld = true, rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.WITHHELD),
            coordinator(cfg).onIncomingSms(sms(presentation = CallerPresentation.WITHHELD))
        )
    }

    @Test
    fun withheld_opt_out_allows_withheld() {
        val cfg = enabled.copy(rejectWithheld = false, rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(presentation = CallerPresentation.WITHHELD))
        )
    }

    // ---------- Case 13: unknown/unavailable presentation fails open ----------
    @Test
    fun unknown_presentation_fails_open() {
        val cfg = enabled.copy(rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(presentation = CallerPresentation.UNKNOWN))
        )
    }

    @Test
    fun unavailable_presentation_fails_open() {
        val cfg = enabled.copy(rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(presentation = CallerPresentation.UNAVAILABLE))
        )
    }

    // ---------- Case 14: empty/null sender fails open ----------
    @Test
    fun null_sender_fails_open() {
        val cfg = enabled.copy(rejectUnknown = true, explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = null))
        )
    }

    @Test
    fun empty_sender_fails_open() {
        val cfg = enabled.copy(rejectUnknown = true, explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = ""))
        )
    }

    @Test
    fun lone_plus_fails_open() {
        val cfg = enabled.copy(rejectUnknown = true, explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "+"))
        )
    }

    // ---------- Case 15: foreign prefix rejects ----------
    @Test
    fun foreign_prefix_rejects_only_after_higher_rules_pass() {
        val uk = sms(sender = "+442071234567")
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.FOREIGN),
            coordinator(enabled.copy(foreignPrefixes = setOf("+44"))).onIncomingSms(uk)
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(enabled).onIncomingSms(uk)
        )
    }

    @Test
    fun foreign_prefix_canonical_matching() {
        // Digit-string form matches through normalize()
        val cfg = enabled.copy(foreignPrefixes = setOf("0044"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.FOREIGN),
            coordinator(cfg).onIncomingSms(sms(sender = "00442071234567"))
        )
    }

    // ---------- Case 15b: saved contact rings despite rejectUnknown/foreign ----------
    @Test
    fun savedContact_ringsDespiteRejectUnknownAndForeign() {
        val cfg = enabled.copy(
            rejectUnknown = true,
            foreignPrefixes = setOf("+44"),
            keywordRules = setOf("OTP|silent_reject"),
        )
        val saved = sms(sender = "+442071234567", identity = CallerIdentity.Saved("Bug"))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(saved),
        )
        // Explicit deny still wins over the saved identity, mirroring call decide().
        val denied = enabled.copy(explicitDeny = setOf("+442071234567"), rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(denied).onIncomingSms(sms(sender = "+442071234567", identity = CallerIdentity.Saved("Bug"))),
        )
    }

    // ---------- Case 15c: unattributable lookup fails open ----------
    @Test
    fun contactsUnavailableAndLookupError_failOpen() {
        val cfg = enabled.copy(rejectUnknown = true, foreignPrefixes = setOf("+44"))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(
                sms(sender = "+442071234567", identity = CallerIdentity.ContactsUnavailable),
            ),
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(
                sms(sender = "+442071234567", identity = CallerIdentity.LookupError),
            ),
        )
        // A confirmed unsaved sender still rejects.
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.UNKNOWN),
            coordinator(cfg).onIncomingSms(
                sms(sender = "+442071234567", identity = CallerIdentity.Unsaved),
            ),
        )
    }

    // ---------- Case 12b: blank sender WITHHELD carry ----------
    @Test
    fun withheld_blank_sender_opt_in_rejects_numberless_text() {
        val cfg = enabled.copy(rejectWithheld = true, rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.WITHHELD),
            coordinator(cfg).onIncomingSms(sms(sender = "", presentation = CallerPresentation.WITHHELD)),
        )
    }

    @Test
    fun withheld_blank_sender_opt_out_allows_numberless_text() {
        val cfg = enabled.copy(rejectWithheld = false, rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "", presentation = CallerPresentation.WITHHELD)),
        )
        // Empty-sender fail-open only when the presentation is not withheld-with-opt-in.
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "", presentation = CallerPresentation.ALLOWED)),
        )
    }

    // ---------- Case 16: SMS screening independent from call screening ----------
    @Test
    fun sms_and_call_keys_are_independent() {
        // Verify that SMS screening role check is independent from call screening role check
        val smsEnabled = enabled.copy(enabled = true)
        val smsDisabled = enabled.copy(enabled = false)

        // Call screening would check roleHeld (true via FakeSnapshots)
        // SMS screening checks smsRoleHeld (true via FakeSnapshots)
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(smsEnabled).onIncomingSms(sms())
        )

        // When disabled, allow passes through
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(smsDisabled).onIncomingSms(sms(sender = "5551234567", presentation = CallerPresentation.WITHHELD))
        )
    }

    // ---------- Additional: SMS role not held fails open ----------
    @Test
    fun sms_role_not_held_fails_open() {
        class SmsRoleNotHeldSnapshots : RoleSnapshotSource {
            override fun snapshot(nowMs: Long): RoleSnapshot = RoleSnapshot(
                takenAtMs = nowMs,
                sdkInt = 35,
                roleAvailable = true,
                roleHeld = true,
                ownComponentEligible = true,
                screeningPermissionGranted = true,
                smsRoleHeld = false  // SMS role not held
            )
        }

        val cfg = enabled.copy(enabled = true, rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.NoResponse,
            SmsScreeningCoordinator(SmsRoleNotHeldSnapshots(), { cfg }, { 0L }).onIncomingSms(sms())
        )
    }

    // ---------- Additional: SMS and call screening have separate allow paths ----------
    @Test
    fun blocked_sms_kept_visible_in_blocked_folder() {
        // Blocked SMS should return Reject (not Allow), ensuring it's stored in blocked folder
        // not silently dropped/lost. The caller (provider) handles storing it in blocked folder.
        val cfg = enabled.copy(
            explicitDeny = setOf("5551234567"),
            rejectUnknown = true
        )
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(cfg).onIncomingSms(sms(sender = "5551234567"))
        )
    }

    // ---------- Shared #36 lists (issue #448 folder slice) ----------

    @Test
    fun sharedCallDenyListBlocksSms() {
        val smsCfg = enabled.copy(explicitAllow = setOf("5551234567"))
        val callCfg = ScreeningConfig(enabled = true, explicitDeny = setOf("5551234567"))
        // Deny still wins over SMS-local allow after union.
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(smsCfg.withSharedCallScreeningLists(callCfg))
                .onIncomingSms(sms(sender = "5551234567")),
        )
    }

    @Test
    fun sharedCallAllowListBeatsKeywordForSms() {
        val smsCfg = enabled.copy(keywordRules = setOf("555|silent_reject"))
        val callCfg = ScreeningConfig(enabled = true, explicitAllow = setOf("+15551234567"))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(smsCfg.withSharedCallScreeningLists(callCfg))
                .onIncomingSms(sms(sender = "5551234567")),
        )
    }

    @Test
    fun sharedListsDoNotLeakSmsLocalEntriesIntoCallConfig() {
        val smsCfg = enabled.copy(explicitDeny = setOf("5550000000"))
        val callCfg = ScreeningConfig(enabled = true)
        val merged = smsCfg.withSharedCallScreeningLists(callCfg)
        assertEquals(setOf("5550000000"), merged.explicitDeny)
        assertTrue(callCfg.explicitDeny.isEmpty())
        // SMS toggles untouched by the merge.
        assertEquals(smsCfg.enabled, merged.enabled)
        assertEquals(smsCfg.rejectUnknown, merged.rejectUnknown)
    }

    @Test
    fun non_blocked_messages_unaffected() {
        // Non-blocked messages should be allowed. rejectUnknown is left off: an
        // unlisted sender would otherwise be rejected as unknown by design, which
        // is not what this test is about.
        val cfg = enabled.copy(
            explicitDeny = setOf("9999999999"),
            rejectUnknown = false
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingSms(sms(sender = "5551234567"))
        )
    }
}