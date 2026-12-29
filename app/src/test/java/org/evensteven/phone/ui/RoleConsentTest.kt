package org.evensteven.phone.ui

import androidx.compose.runtime.mutableStateOf
import org.evensteven.phone.data.RoleConsent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The phone and texting roles are requested only after the user agrees to the data use. */
class RoleConsentTest {

    private val shown = mutableStateOf<RoleConsent?>(null)
    private val launched = mutableListOf<RoleConsent>()
    private val saved = mutableMapOf<RoleConsent, Boolean>()
    private val gate = RoleConsentGate(shown, save = { c, agreed -> saved[c] = agreed }) { launched += it }

    @Test
    fun inlineSetupDisclosureUsesTheSameGateWithoutOpeningAnotherDialog() {
        gate.answerSetupCalls(false)
        assertEquals(false, saved[RoleConsent.CALLS])
        assertTrue(launched.isEmpty())
        assertNull(shown.value)

        gate.answerSetupCalls(true)
        assertEquals(true, saved[RoleConsent.CALLS])
        assertEquals(listOf(RoleConsent.CALLS), launched)
        assertNull(shown.value)
    }

    @Test
    fun setupCannotAnswerAPendingTextsDialog() {
        gate.request(RoleConsent.TEXTS)
        gate.answerSetupCalls(true)
        assertEquals(RoleConsent.TEXTS, shown.value)
        assertTrue(saved.isEmpty())
        assertTrue(launched.isEmpty())
    }

    @Test
    fun aHeldRoleIsNotExplainedOverTheSetupWizard() {
        assertTrue(mayExplainHeldRole(false, false, false, false, setupOpen = false))
        assertFalse(mayExplainHeldRole(false, false, false, false, setupOpen = true))
        assertFalse(mayExplainHeldRole(true, false, false, false, setupOpen = false))
        assertFalse(mayExplainHeldRole(false, true, false, false, setupOpen = false))
        assertFalse(mayExplainHeldRole(false, false, true, false, setupOpen = false))
        assertFalse(mayExplainHeldRole(false, false, false, true, setupOpen = false))
    }

    @Test
    fun aRequestOnlyShowsTheExplanation() {
        RoleConsent.entries.forEach {
            gate.request(it)
            assertEquals(it, shown.value)
        }
        assertTrue(launched.isEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun agreeRequestsThatRoleOnce() {
        RoleConsent.entries.forEach {
            gate.request(it)
            gate.agree()
            gate.agree()
            assertNull(shown.value)
        }
        assertEquals(RoleConsent.entries.toList(), launched)
        assertEquals(RoleConsent.entries.associateWith { true }, saved)
    }

    @Test
    fun notNowRequestsNothingAndTheNextTapAsksAgain() {
        gate.request(RoleConsent.TEXTS)
        gate.notNow()
        gate.agree()
        assertNull(shown.value)
        assertTrue(launched.isEmpty())
        assertEquals(mapOf(RoleConsent.TEXTS to false), saved)
        gate.request(RoleConsent.TEXTS)
        assertEquals(RoleConsent.TEXTS, shown.value)
    }

    @Test
    fun aRoleGivenInAndroidSettingsIsExplainedOncePerOpenUntilAgreed() {
        fun ask(phone: Boolean, texts: Boolean, agreed: Set<RoleConsent> = emptySet(), asked: Set<RoleConsent> = emptySet()) =
            heldRoleToExplain(phone, texts, { it in agreed }, asked)
        assertNull(ask(phone = false, texts = false))
        assertEquals(RoleConsent.CALLS, ask(phone = true, texts = true))
        assertEquals(RoleConsent.TEXTS, ask(phone = true, texts = true, agreed = setOf(RoleConsent.CALLS)))
        assertEquals(RoleConsent.TEXTS, ask(phone = true, texts = true, asked = setOf(RoleConsent.CALLS)))
        assertNull(ask(phone = true, texts = true, agreed = RoleConsent.entries.toSet()))
        assertNull(ask(phone = true, texts = false, asked = setOf(RoleConsent.CALLS)))
    }

    @Test
    fun anOldRoleAgreementWithoutContactsIsExplainedAgain() {
        val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt").readText()
        val call = main.substringAfter("heldRoleToExplain(\n").substringBefore("?.let {")
        // #1605: an agreement from before contacts were disclosed counts only
        // with contacts access too, so the held role is explained once after
        // the update instead of never being asked again.
        assertTrue(
            call.contains("RoleConsentStore.isAgreed(context, it) && RoleConsentStore.contactsAccess(context)")
        )
    }

    @Test
    fun consentBodiesHaveOneBulletPerUse() {
        val strings = source("src/main/res/values/strings.xml").readLines()
        for ((role, count) in listOf("calls" to 2, "texts" to 3)) {
            val body = strings.single { it.contains("name=\"role_consent_${role}_body\"") }
            assertEquals(count, body.split("\\n").count { it.startsWith("• ") })
            assertFalse(body.contains("REAL bullets"))
        }
    }

    private fun source(path: String) = listOf(File(path), File("app/$path")).first { it.exists() }

    @Test
    fun everyRoleRequestInTheAppGoesThroughTheGate() {
        val callers = source("src/main/java").walk().filter { it.extension == "kt" }
            .associateWith { it.readText() }
        fun uses(text: String) = callers.entries.sumOf { it.value.split(text).size - 1 }
        val main = callers.entries.single { it.key.name == "MainActivity.kt" }.value

        // Defined once, called once: from the gate.
        assertEquals(2, uses("launchDefaultDialerRequest"))
        assertEquals(2, uses("launchSmsRoleRequest"))
        val gateBody = main.substringAfter("RoleConsentGate(\n").substringBefore("val requestDefaultDialer")
        assertTrue(gateBody.contains("RoleConsent.CALLS -> launchDefaultDialerRequest()"))
        assertTrue(gateBody.contains("RoleConsent.TEXTS -> launchSmsRoleRequest()"))
        // Nothing else creates or launches a request: the setup wizard only
        // probes whether the dialer-role request can be created at all
        // (SetupWizard.kt readSnapshot) and never launches one.
        assertEquals(2, uses("DefaultDialerHelper.createRequestDefaultDialerIntent("))
        val wizard = callers.entries.single { it.key.name == "SetupWizard.kt" }.value
        assertTrue(wizard.contains("createRequestDefaultDialerIntent(context) != null"))
        assertFalse(wizard.contains("defaultDialerLauncher.launch("))
        assertEquals(1, uses("SmsRoleSupportHolder.requestIntent("))
        assertEquals(1, uses("defaultDialerLauncher.launch("))
        assertEquals(2, uses("smsRoleLauncher.launch("))
        val dialer = main.substringAfter("val launchDefaultDialerRequest").substringBefore("val requestScreeningRole")
        val sms = main.substringAfter("val launchSmsRoleRequest").substringBefore("val shownRoleConsent")
        assertTrue(dialer.contains("defaultDialerLauncher.launch("))
        assertEquals(3, sms.split("smsRoleLauncher.launch(").size)
    }

    private fun function(path: String, name: String) =
        source("src/main/java/org/evensteven/phone/$path").readText()
            .substringAfter("fun $name(").substringBefore("\n    }")

    @Test
    fun callHistoryNeedsThePhoneRoleAndTheAgreement() {
        val access = function("telecom/DefaultDialerHelper.kt", "hasCallLogAccess").substringBefore("\n\n")
        assertTrue(access.contains("isDefaultDialer(context) &&"))
        assertTrue(access.contains("RoleConsentStore.isAgreed(context, RoleConsent.CALLS) &&"))
        // Both readers of Android's call log ask that one question, not the permission alone.
        val repository = "data/UnifiedCallLogRepository.kt"
        assertTrue(function(repository, "wasRecentlyDialled").contains("simHistoryAllowed = DefaultDialerHelper.hasCallLogAccess(appContext)"))
        assertTrue(function(repository, "readSystemCellularLogs").contains("if (!DefaultDialerHelper.hasCallLogAccess(appContext)) return emptyList()"))
        assertFalse(source("src/main/java/org/evensteven/phone/$repository").readText().contains("permission.READ_CALL_LOG"))
    }

    @Test
    fun simTextHistoryNeedsTheTextingRoleAndTheAgreement() {
        val history = "sms/ProofCarrierSmsHistorySupport.kt"
        listOf("loadHistory", "blockedMessages", "conversations").forEach {
            assertTrue(it, function(history, it).contains("isSmsRoleHeld() || !textsAgreed(context)"))
        }
    }

    @Test
    fun heldTextsStayQueuedWithoutTheRoleOrTheAgreement() {
        val runtime = source("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
        listOf("surfaceHeldQueue", "notifyHeldTexts").forEach {
            // First statement: before the queue is opened, so nothing is shown or marked.
            assertTrue(it, runtime.substringAfter("fun $it(context: Context) {\n").trimStart().startsWith("if (!mayShowHeldTexts(context)) return"))
        }
        val may = runtime.substringAfter("fun mayShowHeldTexts(").substringBefore("\n\n")
        assertTrue(may.contains("AndroidSmsRoleGate(context).isSmsRoleHeld() &&"))
        assertTrue(may.contains("RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)"))
    }

    @Test
    fun beforeAgreementATextNoticeNamesNoSenderAndQuotesNothing() {
        val runtime = source("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
        val alert = runtime.substringAfter("internal fun postCarrierAlert(").substringBefore("internal fun postRefusedSmsAlert(")
        val gate = alert.indexOf("if (!RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)) {")
        assertTrue(gate in 0 until alert.indexOf("setContentTitle(from)"))
        assertTrue(gate < alert.indexOf(".addAction(replyAction)"))
        assertTrue(alert.substring(gate).contains("return postNoticeWithoutContent(context, line, threadKey)"))
        val plain = runtime.substringAfter("internal fun postNoticeWithoutContent(").substringBefore("internal fun postCarrierAlert(")
        listOf("sender", "body", "addAction", "TextNoticeNames").forEach { assertFalse(it, plain.contains(it)) }
        // Works after EvenSteven stopped being the texting app too (dropped picture).
        assertFalse(plain.contains("isSmsRoleHeld"))
    }

    @Test
    fun beforeAgreementAFlashTextIsStoredInsteadOfShown() {
        val runtime = source("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
        val flash = runtime.indexOf("if (flashText && RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)) {")
        assertTrue(flash in 0 until runtime.indexOf("FlashSms.showText("))
        assertTrue(runtime.indexOf("DurableSmsDelivery(") > flash)
        // #1513: the same while the app's own database is down.
        val databaseDown = runtime.substringAfter("private fun deliverWithoutPrivateDatabase(").substringBefore("\n}\n")
        assertTrue(databaseDown.contains("if (flashText && !blocked && RoleConsentStore.isAgreed(context, RoleConsent.TEXTS) && FlashSms.showText("))
    }

    @Test
    fun aTextThatCouldNotBeSavedIsStillShown() {
        val runtime = source("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
        // That notice may be the only copy, so it never waits for the agreement.
        val failure = runtime.substringAfter("internal fun postCarrierStorageFailureAlert(").substringBefore("private fun queueHeldText(")
        val refused = runtime.substringAfter("internal fun postRefusedSmsAlert(").substringBefore("internal fun postCarrierSendResult(")
        assertFalse(failure.contains("RoleConsentStore"))
        assertFalse(refused.contains("RoleConsentStore"))
    }

    @Test
    fun theExplanationNeverCoversACallOrANumberToDial() {
        val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt").readText()
        // What the answer is for each of these: aHeldRoleIsNotExplainedOverTheSetupWizard.
        val wiring = main.substringAfter("val mayExplain = mayExplainHeldRole(").substringBefore("\n    )\n")
        listOf(
            "callUp = callState.primaryCall != null,",
            "dialpadOpen = showDialpad,",
            "eventWaiting = incomingEvent != null,",
            "wayOutOpen = roleWayOut != null,",
            "setupOpen = setup.visible,",
        ).forEach { assertTrue(it, wiring.contains(it)) }
        assertTrue(main.contains("if (!mayExplain || shownRoleConsent.value != null) return@LaunchedEffect"))
    }

    @Test
    fun notNowForAHeldRoleOffersTheWayToAnotherApp() {
        val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt").readText()
        val answer = main.substringAfter("RoleConsentDialog(\n").substringBefore("roleWayOut?.let")
        assertTrue(answer.contains("RoleConsent.CALLS -> isDefaultDialer"))
        assertTrue(answer.contains("RoleConsent.TEXTS -> smsRoleAction == SmsRoleAction.ALREADY_HELD"))
        assertTrue(answer.contains("if (held) roleWayOut = consent"))
        assertTrue(main.substringAfter("RoleWayOutDialog(").contains("createDefaultAppsSettingsIntent()"))
    }

    @Test
    fun recentsSaysThatMobileCallsAreHiddenInsteadOfEmpty() {
        val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt").readText()
        assertTrue(main.contains("onExplainSimCalls = requestDefaultDialer.takeIf { isDefaultDialer && !callsAgreed }"))
        val tab = source("src/main/java/org/evensteven/phone/ui/RecentsTab.kt").readText()
        assertTrue(tab.contains("val explainSimCalls = onExplainSimCalls?.takeIf { filter != RecentsFilter.SIP }"))
        // Instead of the empty text, and above a list of internet calls.
        val empty = tab.substringAfter("if (logs.isEmpty()) {")
        assertTrue(empty.substringBefore("R.string.recents_empty").contains("SimCallsHiddenNote(explainSimCalls)"))
        assertTrue(empty.substringAfter("R.string.recents_empty").substringBefore("LazyColumn(").contains("SimCallsHiddenNote(it"))
    }

    @Test
    fun tappingATextNoticeExplainsAgainAfterNotNow() {
        val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt").readText()
        val opened = main.substringAfter("if (incomingEvent.openMessageThreadKey.isNotBlank()) {").substringBefore("onConsumeIncomingEvent()")
        assertTrue(opened.contains("heldRolesAsked = heldRolesAsked - RoleConsent.TEXTS"))
        assertTrue(main.contains("LaunchedEffect(isDefaultDialer, smsRoleAction, mayExplain, shownRoleConsent.value, heldRolesAsked)"))
        // Same rule, by behaviour: asked once per open, and again when taken out.
        val ask = { asked: Set<RoleConsent> -> heldRoleToExplain(false, true, { false }, asked) }
        assertEquals(null, ask(setOf(RoleConsent.TEXTS)))
        assertEquals(RoleConsent.TEXTS, ask(emptySet()))
    }

    @Test
    fun aPictureFinishedAfterTheSwitchIsNotParsedReadOrAcknowledged() {
        val fetched = source("src/main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt").readText()
            .substringAfter("\"org.evensteven.phone.MMS_FETCHED\" ->").substringBefore("else -> log(\"ACK")
        val gate = fetched.indexOf("if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) {\n                    log(\"FETCH category=role_lost\")")
        assertTrue(gate >= 0)
        // Not silent (the user is told), but without the sender or any content.
        val lost = fetched.substring(gate).substringBefore("                }\n")
        assertTrue(lost.contains("postNoticeWithoutContent(c, c.getString(R.string.messages_mms_picture_not_downloaded))"))
        assertTrue(lost.trimEnd().endsWith("return"))
        listOf("readBoundedFile", "notifyDownloadFailed", "contentResolver", "sendMultimediaMessage").forEach {
            assertTrue(it, fetched.indexOf(it) > gate)
        }
    }

    @Test
    fun settingsHasNoRecordingSwitch() {
        val settings = source("src/main/java/org/evensteven/phone/ui/settings/SettingsAppearanceSections.kt").readText()
        assertFalse(settings.contains("R.string.recording_title"))
        assertFalse(settings.contains("settings_recording_switch"))
        assertTrue(source("src/main/res/raw/privacy_notice.txt").readText().contains("This version cannot record calls."))
    }

    @Test
    fun thePrivacyTextsMatchScreeningAndRecording() {
        val kept = source("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt").readText()
            .substringAfter("MAX_SCREENED_CALLS = ").substringBefore("\n")
        val policy = listOf(File("../PRIVACY.md"), File("PRIVACY.md")).first { it.exists() }
        listOf(source("src/main/res/raw/privacy_notice.txt"), policy).forEach {
            val text = it.readText()
            assertTrue(it.name, text.contains("This version cannot record calls."))
            assertTrue(it.name, text.contains("For the newest $kept calls it blocked or silenced, it keeps the time, the reason"))
            assertFalse(it.name, text.contains("no screening history"))
        }
    }
}
