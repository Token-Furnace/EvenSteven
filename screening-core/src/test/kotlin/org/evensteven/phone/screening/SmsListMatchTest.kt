package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ES-SMS23 slice A: texts spam-list action core (SmsListMatchTest).
 *
 * Pins the pure texts-channel list core: [TextsListChoice]/[TextsListAction]
 * helpers, the [ScreeningRules.decideSms] textsListAction placement with its
 * immunity (nonphone sender, exactly-5-digit shortcode, OTP-like body,
 * emergency bypass) and the [SmsScreeningCoordinator.onIncomingSms] optional
 * textsListAction threading.
 */
class SmsListMatchTest {

    private val enabled = SmsScreeningConfig(enabled = true)

    private fun sms(
        sender: String? = "+12045550199",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
        body: String = "",
    ) = IncomingSms(sender, presentation, identity, body)

    private fun decide(
        sender: String? = "+12045550199",
        body: String = "",
        config: SmsScreeningConfig = enabled,
        action: TextsListAction? = null,
        identity: CallerIdentity = CallerIdentity.Unsaved,
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
    ): ScreeningDecision =
        ScreeningRules.decideSms(IncomingSms(sender, presentation, identity, body), config, action)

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

    private fun coordinator(
        configProvider: () -> SmsScreeningConfig = { enabled },
    ) = SmsScreeningCoordinator(FakeSnapshots(), configProvider, { 0L }, budgetMs = 500)

    // ---------- list-match hit / miss ----------

    @Test
    fun listMatchHit_moveToBlocked_rejectsSpamList() {
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            decide(action = TextsListAction.MoveToBlocked),
        )
        // Empty body control: action applies on the plain fall-through AllowRing.
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            decide(sender = "5551234567", body = "", action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun listMatchMiss_nullAction_allowRingUnchanged() {
        assertEquals(ScreeningDecision.AllowRing, decide(action = null))
        assertEquals(ScreeningDecision.AllowRing, decide())
    }

    @Test
    fun nullActionDefault_matchesLegacyTwoArg() {
        val legacy = ScreeningRules.decideSms(sms(), enabled)
        assertEquals(legacy, decide(action = null))
        assertEquals(legacy, ScreeningRules.decideSms(sms(), enabled, null))
    }

    // ---------- protections win over list ----------

    @Test
    fun allowBeatsList_moveToBlocked_staysAllowRing() {
        val cfg = enabled.copy(explicitAllow = setOf("+12045550199"))
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(config = cfg, action = TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(config = cfg, action = TextsListAction.Warn),
        )
    }

    @Test
    fun savedContactProtection_beatsList() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(identity = CallerIdentity.Saved("Bug"), action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun contactsUnavailableAndLookupError_failOpen_beatsList() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(identity = CallerIdentity.ContactsUnavailable, action = TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(identity = CallerIdentity.LookupError, action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun emergencyBypass_beatsListAction() {
        val cfg = enabled.copy(
            explicitDeny = setOf("911"),
            rejectUnknown = true,
            rejectWithheld = true,
            keywordRules = setOf("OTP|silent_reject"),
        )
        for (form in listOf("911", "+911", "0911", "+1911", "1911")) {
            assertEquals(
                "emergency form $form must bypass the list action",
                ScreeningDecision.AllowRing,
                ScreeningRules.decideSms(
                    IncomingSms(form, CallerPresentation.WITHHELD, CallerIdentity.Unsaved, "OTP 911 help"),
                    cfg,
                    TextsListAction.MoveToBlocked,
                ),
            )
        }
    }

    // ---------- #1392 allowed numbers ring with screening off too ----------

    @Test
    fun allowedNumber_screeningOff_listMoveToBlocked_deliversAndAnnounces() {
        val off = SmsScreeningConfig(enabled = false, explicitAllow = setOf("+15550000123"))
        val sms = IncomingSms("+15550000123", CallerPresentation.ALLOWED, CallerIdentity.Unsaved, "")
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(sms, off, TextsListAction.MoveToBlocked),
        )
        // Warn must not warn an allowed sender either: delivered, announced, no warning notice.
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(sms, off, TextsListAction.Warn),
        )
        // Control: the same listed number without the allow entry still moves to Blocked.
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            ScreeningRules.decideSms(sms, SmsScreeningConfig(enabled = false), TextsListAction.MoveToBlocked),
        )
        // Coordinator level: AllowRing delivers and announces (Allow), never Blocked.
        assertEquals(
            ScreeningOutcome.Allow,
            SmsScreeningCoordinator(FakeSnapshots(), { off }, { 0L }, budgetMs = 500)
                .onIncomingSms(sms, TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun allowedNumber_screeningOff_canonicalForms_deliver() {
        // NANP-canonical matching exactly like the screening-on path: a
        // 10-digit allow entry equates the 11-digit +1 trunk form and vice versa.
        val off10 = SmsScreeningConfig(enabled = false, explicitAllow = setOf("5550000123"))
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(
                IncomingSms("+15550000123", CallerPresentation.ALLOWED, CallerIdentity.Unsaved, ""),
                off10,
                TextsListAction.MoveToBlocked,
            ),
        )
        val off11 = SmsScreeningConfig(enabled = false, explicitAllow = setOf("+15550000123"))
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(
                IncomingSms("5550000123", CallerPresentation.ALLOWED, CallerIdentity.Unsaved, ""),
                off11,
                TextsListAction.MoveToBlocked,
            ),
        )
        // A different number is not allowed: the list still moves it to Blocked.
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            ScreeningRules.decideSms(
                IncomingSms("+15550000999", CallerPresentation.ALLOWED, CallerIdentity.Unsaved, ""),
                off11,
                TextsListAction.MoveToBlocked,
            ),
        )
    }

    @Test
    fun allowedNumber_screeningOn_listMoveToBlocked_deliversAndAnnounces() {
        val on = SmsScreeningConfig(enabled = true, explicitAllow = setOf("+15550000123"))
        val sms = IncomingSms("+15550000123", CallerPresentation.ALLOWED, CallerIdentity.Unsaved, "")
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(sms, on, TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(sms, on, TextsListAction.Warn),
        )
        // An allowed sender is never keyword-rejected either (review HOLD #498),
        // screening on.
        val onKeyword = on.copy(keywordRules = setOf("hello|silent_reject"))
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(
                IncomingSms("+15550000123", CallerPresentation.ALLOWED, CallerIdentity.Unsaved, "hello there"),
                onKeyword,
                TextsListAction.MoveToBlocked,
            ),
        )
        assertEquals(
            ScreeningOutcome.Allow,
            SmsScreeningCoordinator(FakeSnapshots(), { on }, { 0L }, budgetMs = 500)
                .onIncomingSms(sms, TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun emergencySender_screeningOff_bypassesListAction() {
        val off = SmsScreeningConfig(enabled = false)
        for (form in listOf("911", "+911", "0911", "+1911", "1911", "112", "999", "000")) {
            assertEquals(
                "emergency form $form must bypass the list action with screening off",
                ScreeningDecision.AllowRing,
                ScreeningRules.decideSms(
                    IncomingSms(form, CallerPresentation.WITHHELD, CallerIdentity.Unsaved, "OTP 911 help"),
                    off,
                    TextsListAction.MoveToBlocked,
                ),
            )
        }
        // Control: a longer number that merely starts with a core is not emergency.
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            ScreeningRules.decideSms(
                IncomingSms("9115550199", CallerPresentation.ALLOWED, CallerIdentity.Unsaved, ""),
                off,
                TextsListAction.MoveToBlocked,
            ),
        )
    }

    // ---------- existing reject/silent-reject unchanged by list action ----------

    @Test
    fun existingDeny_unchangedByListAction() {
        val cfg = enabled.copy(explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            decide(config = cfg, action = TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            decide(config = cfg, action = TextsListAction.Warn),
        )
        // Deny still wins over a saved contact with the list action present.
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            decide(config = cfg, identity = CallerIdentity.Saved("Bug"), action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun existingUnknownReject_unchangedByListAction() {
        val cfg = enabled.copy(rejectUnknown = true)
        assertEquals(
            ScreeningDecision.SilentReject(RejectReason.UNKNOWN),
            decide(config = cfg, action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun existingForeignReject_unchangedByListAction() {
        val cfg = enabled.copy(foreignPrefixes = setOf("+44"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.FOREIGN),
            decide(sender = "+442071234567", config = cfg, action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun existingWithheld_unchangedByListAction() {
        val cfg = enabled.copy(rejectWithheld = true)
        assertEquals(
            ScreeningDecision.SilentReject(RejectReason.WITHHELD),
            decide(presentation = CallerPresentation.WITHHELD, config = cfg, action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun withheldOptOut_failOpen_unchangedByListAction() {
        val cfg = enabled.copy(rejectWithheld = false)
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(presentation = CallerPresentation.WITHHELD, config = cfg, action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun unknownPresentation_failOpen_unchangedByListAction() {
        val cfg = enabled.copy(rejectUnknown = true)
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(presentation = CallerPresentation.UNKNOWN, config = cfg, action = TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(presentation = CallerPresentation.UNAVAILABLE, config = cfg, action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun keywordRejects_unchangedByListAction() {
        val cfgSilent = enabled.copy(keywordRules = setOf("555|silent_reject"))
        assertEquals(
            ScreeningDecision.SilentReject(RejectReason.UNKNOWN),
            decide(sender = "5551234567", body = "hello 555 world", config = cfgSilent, action = TextsListAction.MoveToBlocked),
        )
        val cfgFolder = enabled.copy(keywordRules = setOf("bank|reject_to_folder"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            decide(sender = "5551234567", body = "bank alert now", config = cfgFolder, action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun nullSender_failOpen_unchangedByListAction() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = null, action = TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "", action = TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "+", action = TextsListAction.MoveToBlocked),
        )
    }

    // ---------- warning-only default ----------

    @Test
    fun warningOnly_default_deliversNormally() {
        assertEquals(ScreeningDecision.AllowWarn(), decide(action = TextsListAction.Warn))
        assertEquals(
            ScreeningDecision.AllowWarn(),
            decide(sender = "5551234567", action = TextsListAction.Warn),
        )
        // Warn never turns an existing reject into allow.
        val cfg = enabled.copy(rejectUnknown = true)
        assertEquals(
            ScreeningDecision.SilentReject(RejectReason.UNKNOWN),
            decide(config = cfg, action = TextsListAction.Warn),
        )
    }

    // ---------- shortcode / nonphone immunity ----------

    @Test
    fun shortcode5Digit_immunity_ignoresListAction() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "12345", action = TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "12345", action = TextsListAction.Warn),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "55512", action = TextsListAction.MoveToBlocked),
        )
        // Exactly five digits behind a '+': digits-only test still nonphone.
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "+12345", action = TextsListAction.MoveToBlocked),
        )
        // Control: a 10-digit sender is not a shortcode, action applies.
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            decide(sender = "5551234567", action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun nonphoneSender_immunity_ignoresListAction() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "SERVICE", action = TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "short-code", action = TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "SERVICE", action = TextsListAction.Warn),
        )
    }

    // ---------- OTP-like immunity (exact regex pins) ----------

    @Test
    fun otpLikeBody_immunity_moveIgnored() {
        val immuneBodies = listOf(
            "code 123456",
            "OTP: 987654",
            "pin - 12345678",
            "verification.code 1234",
            "verify 12345678",
            "CODE 555123",
            "passcode 1234567",
            "hello 123456 otp there",
            "123456 code",
            "654321 otp",
            "1234:code",
            "12345678-code",
            "12345  code",
            "123456 Code",
            "Su código es 123456",
            "Votre code de verification 654321",
            "Ihr Bestätigungscode 112233",
            "認証コード 123456",
            "Your verification code is 123456",
        )
        for (body in immuneBodies) {
            assertEquals(
                "OTP-like body must ignore MOVE: $body",
                ScreeningDecision.AllowRing,
                decide(sender = "5551234567", body = body, action = TextsListAction.MoveToBlocked),
            )
        }
    }

    @Test
    fun otpLikeBody_immunity_warnIgnored() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "5551234567", body = "code 123456", action = TextsListAction.Warn),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "5551234567", body = "123456 otp", action = TextsListAction.Warn),
        )
    }

    @Test
    fun otpLikeBody_notImmune_control_listActionApplies() {
        val notImmune = listOf(
            "hello world",
            "Win a prize 123456",
            "code 123",
            "code 123456789",
            "acode 123456",
            "code123456",
            "code" + " ".repeat(25) + "123456",
            "123 code",
            "12345 codes",
            "123456789 code",
            "123456 cod",
        )
        for (body in notImmune) {
            assertEquals(
                "non-OTP-like body must keep MOVE: $body",
                ScreeningDecision.Reject(RejectReason.SPAM_LIST),
                decide(sender = "5551234567", body = body, action = TextsListAction.MoveToBlocked),
            )
        }
    }

    @Test
    fun otpImmunity_additionalVerificationPhrasings_immuneOnWarnAndMove() {
        val bodies = listOf(
            "Your verification code is 123456",
            "123456 is your verification code",
            "your verification code is 123456",
            "123456 is your verification code now",
        )
        bodies.forEach { body ->
            assertEquals(
                ScreeningDecision.AllowRing,
                decide(sender = "+12045550199", body = body, action = TextsListAction.MoveToBlocked),
            )
            assertEquals(
                ScreeningDecision.AllowRing,
                decide(sender = "+12045550199", body = body, action = TextsListAction.Warn),
            )
        }
    }

    @Test
    fun otpImmunity_nonOtpDigitMessagesStillMatchLists() {
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            decide(sender = "+12045550199", body = "reminder about blue code 5555555555 long", action = TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun otpImmunity_readsBody_only_notSenderDigits() {
        // Digits in the sender never make the body OTP-like.
        // #1045 merged isShortCodeOrName: a 3-8 digit sender without '+' is a
        // short code/name, not a phone -> list action ignored (deliver normally).
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "12345678", action = TextsListAction.MoveToBlocked),
        )
        // The keyword-rule body still reaches the OTP detector only for immunity.
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "5551234567", body = "code 123456", action = TextsListAction.MoveToBlocked),
        )
    }

    // ---------- strongest per channel / list name ----------

    @Test
    fun strongestPerChannel_moveBeatsWarnBeatsOff() {
        assertEquals(
            TextsListAction.MoveToBlocked,
            strongestTextsAction(listOf(TextsListChoice.WARN, TextsListChoice.MOVE_TO_BLOCKED)),
        )
        assertEquals(
            TextsListAction.MoveToBlocked,
            strongestTextsAction(listOf(TextsListChoice.OFF, TextsListChoice.WARN, TextsListChoice.MOVE_TO_BLOCKED)),
        )
        assertEquals(
            TextsListAction.Warn,
            strongestTextsAction(listOf(TextsListChoice.OFF, TextsListChoice.WARN)),
        )
        assertEquals(TextsListAction.Warn, strongestTextsAction(listOf(TextsListChoice.WARN)))
        assertEquals(null, strongestTextsAction(listOf(TextsListChoice.OFF, TextsListChoice.OFF)))
        assertEquals(null, strongestTextsAction(emptyList()))
    }

    @Test
    fun chooseListName_deterministic_firstAmongStrongest() {
        assertEquals(
            "beta",
            chooseListName(listOf("alpha" to TextsListChoice.WARN, "beta" to TextsListChoice.MOVE_TO_BLOCKED, "gamma" to TextsListChoice.MOVE_TO_BLOCKED)),
        )
        assertEquals(
            "alpha",
            chooseListName(listOf("alpha" to TextsListChoice.WARN, "beta" to TextsListChoice.WARN)),
        )
        assertEquals(
            "warn1",
            chooseListName(listOf("off1" to TextsListChoice.OFF, "warn1" to TextsListChoice.WARN)),
        )
        assertEquals(null, chooseListName(emptyList()))
    }

    // ---------- coordinator threading ----------

    @Test
    fun coordinatorThreads_textsListAction_toDecideSms() {
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.SPAM_LIST),
            coordinator().onIncomingSms(sms(), TextsListAction.MoveToBlocked),
        )
        assertEquals(
            ScreeningOutcome.AllowWithWarn(),
            coordinator().onIncomingSms(sms(), TextsListAction.Warn),
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator().onIncomingSms(sms(sender = "12345"), TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun coordinatorNullActionDefault_legacy() {
        assertEquals(ScreeningOutcome.Allow, coordinator().onIncomingSms(sms()))
        assertEquals(ScreeningOutcome.Allow, coordinator().onIncomingSms(sms(), null))
        val cfg = enabled.copy(rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.UNKNOWN),
            coordinator({ cfg }).onIncomingSms(sms(), TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun coordinatorRoleGate_stillFailOpen_withListAction() {
        class NoSmsRole : RoleSnapshotSource {
            override fun snapshot(nowMs: Long): RoleSnapshot = RoleSnapshot(
                takenAtMs = nowMs,
                sdkInt = 35,
                roleAvailable = true,
                roleHeld = true,
                ownComponentEligible = true,
                screeningPermissionGranted = true,
                smsRoleHeld = false,
            )
        }
        val outcome = SmsScreeningCoordinator(NoSmsRole(), { enabled }, { 0L })
            .onIncomingSms(sms(), TextsListAction.MoveToBlocked)
        assertEquals(ScreeningOutcome.NoResponse, outcome)
    }
}
