package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-SMS23 slice B source pins for the Android-bound wiring in
 * AndroidSmsDeliveryRuntime.kt (host JVM cannot drive the receiver path;
 * repo precedent: EligibilityFailureLoggingTest).
 */
class TextsListWiringSourcePinTest {

    private fun readSource(): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun blockedBranchStaysReasonGenericForSpamList() {
        val source = readSource()
        val blocked = source.substringAfter("when (val outcome = screened.outcome)")
            .substringBefore("else -> Unit // Allow")
        assertTrue("blocked folder save must stay in the Reject branch", blocked.contains("store.saveBlockedSms("))
        assertTrue("audit reason must stay generic reason.name", blocked.contains("reason.name"))
        assertTrue("no provider insert in the blocked branch", !blocked.contains(".insert("))
    }

    @Test
    fun textsScanThreadsActionIntoCoordinatorOptionalArg() {
        val source = readSource()
        val call = source.substringAfter("val scan = textsScan(")
            .substringBefore("val warnListName = when {")
        assertTrue(call.contains("scan.action"))
        assertTrue(call.contains("coordinator.onIncomingSms("))
    }

    @Test
    fun warnNoticeExactlyOnePerSenderStableId() {
        val source = readSource()
        assertTrue(source.contains("postTextsWarnNotice(context, complete.message.key.subscriptionId, complete.message.key.sender, screened.warnListName)"))
        val notice = source.substringAfter("private fun postTextsWarnNotice(")
            .substringBefore("\nprivate const val TEXTS_WARN_NOTIF_ID")
        assertTrue(notice.contains("setOnlyAlertOnce(true)"))
        assertTrue(notice.contains("\"sms-texts-warn:\$subscriptionId:\$sender\""))
        assertTrue(notice.contains("R.string.spam_warning, listName"))
        assertTrue("single chosen name, never per-list duplicates", notice.contains("listName)"))
        assertFalse("notice content never carries the message body", notice.contains("getContentText(body") || notice.contains(".body"))
    }

    @Test
    fun warnNoticeOnlyOnWarnAllowSingleListName() {
        val source = readSource()
        val wiring = source.substringAfter("val warnListName = when {")
            .substringBefore("return SmsScreeningResult(outcome, warnListName)")
        assertTrue(wiring.contains("TextsListAction.Warn"))
        assertTrue(wiring.contains("ScreeningOutcome.Allow"))
        assertTrue(wiring.contains("scan.warnListName"))
    }

    @Test
    fun boardAlignedStorageKeysAndIsolationFromCallKeys() {
        val source = readSource()
        val scan = source.substringAfter("internal fun textsScan(")
            .substringBefore("private fun textsChoiceFrom(")
        // ONE shared resolver: the scan delegates choice resolution and keeps no
        // local board-aligned key literals of its own (single-source grep target).
        assertTrue(scan.contains("effectiveTextsChoiceFor(subscriptionId, list.id)"))
        assertFalse(scan.contains("sms_texts_sim_"))
        assertFalse(scan.contains("sms_texts_choice_"))
        assertFalse(scan.contains("sms_texts_all_default"))
        assertFalse(scan.contains("evensteven_settings"))
        assertFalse(scan.contains("screening_"))
        assertFalse(scan.contains("evensteven_sms_screening"))
    }

    @Test
    fun unknownSubscriptionBeltFailsOpenNoMatch() {
        val source = readSource()
        val scan = source.substringAfter("internal fun textsScan(")
            .substringBefore("private fun textsChoiceFrom(")
        assertTrue(scan.contains("DEFAULT_SUBSCRIPTION_ID"))
        assertTrue(scan.contains("TextsScan(null, null)"))
        assertTrue(scan.contains("bindings.none"))
    }

    @Test
    fun categoryOnlyLogLinesCarryNoDigitsOrBody() {
        val source = readSource()
        assertTrue(source.contains("SMS_TEXTS category=scan matches="))
        assertTrue(source.contains("TEXTS_WARN_NOTICE category=failed error="))
        val scanLog = source.substringAfter("SMS_TEXTS category=scan")
            .substringBefore("\n")
        assertFalse(scanLog.contains("sender"))
        assertFalse(scanLog.contains("body"))
    }

    @Test
    fun smsOffChoiceSkipsDownloadedListMatch() {
        // ES958-TEXT: a downloaded list that blocks calls must not match
        // SMS when its Texts choice resolves OFF — the scan skips the
        // list before any number comparison (loaded-numbers check below
        // is reached only for choice != OFF lists).
        val source = readSource()
        val scan = source.substringAfter("internal fun textsScan(")
            .substringBefore("private fun textsChoiceFrom(")
        assertTrue(
            "choice OFF must skip the list before matching",
            scan.contains("TextsListChoice.OFF) continue"),
        )
        val offSkip = scan.indexOf("TextsListChoice.OFF) continue")
        val loadedCheck = scan.indexOf("loadedNumbers[list.id] ?: continue")
        assertTrue("OFF skip must precede the loaded-numbers match", offSkip in 0 until loadedCheck)
    }

    @Test
    fun manualExplicitListsAreTheOnlyCallSharing() {
        // ES958-TEXT distinction: PERSONALLY ENTERED explicit deny/allow
        // numbers are shared call<->SMS by design (union in configProvider);
        // downloaded lists reach SMS only through the Texts choice above.
        val source = readSource()
        val provider = source.substringAfter("configProvider = {")
            .substringBefore("clockMs = { android.os.SystemClock.elapsedRealtime() }")
        assertTrue(provider.contains("withSharedCallScreeningLists(call)"))
        assertTrue(provider.contains("SmsScreeningConfigCodec.decode"))
        assertTrue(provider.contains("ScreeningConfigCodec.decode"))
    }

    @Test
    fun listsNotLoadedFailOpenNoMatch() {
        val source = readSource()
        val scan = source.substringAfter("internal fun textsScan(")
            .substringBefore("private fun textsChoiceFrom(")
        assertTrue(scan.contains("loadedNumbers[list.id] ?: continue"))
    }
}
