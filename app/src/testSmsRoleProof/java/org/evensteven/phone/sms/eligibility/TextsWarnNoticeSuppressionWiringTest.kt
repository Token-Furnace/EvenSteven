package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-SMS23 unified active-thread suppression pins for postTextsWarnNotice
 * (mirrors CarrierSmsArrivalSuppressionWiringTest for postCarrierAlert): the
 * Warn notice must honor the same open-conversation suppression as the
 * carrier alert - threadKey computed before the active check, markRead and
 * return before any notify on the active path - while Warn is never a
 * failure notice, Blocked stays silent by construction, and delivery's
 * recorded AllowWithWarn decision is persisted fail-open for the open-thread
 * banner (no duplicate matcher).
 */
class TextsWarnNoticeSuppressionWiringTest {

    private fun readSource(): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"),
    ).first { it.exists() }.readText()

    private fun noticeBody(): String = readSource()
        .substringAfter("private fun postTextsWarnNotice(")
        .substringBefore("\nprivate const val TEXTS_WARN_NOTIF_ID")

    @Test
    fun activeThreadSuppressesNoticeAndMarksReadBeforeNotify() {
        val fn = noticeBody()
        val threadKeyAt = fn.indexOf("carrierThreadKey(")
        val activeAt = fn.indexOf("activeMessageThreadKey")
        val markReadAt = fn.indexOf("CarrierSmsHistoryHolder.markRead(")
        val notifyAt = fn.indexOf("manager.notify(")

        assertTrue("threadKey must be computed", threadKeyAt >= 0)
        assertTrue("active-thread key must be consulted", activeAt >= 0)
        assertTrue("active path must mark the thread read", markReadAt >= 0)
        assertTrue("notification post must exist", notifyAt >= 0)
        assertTrue("threadKey computed before active-thread check", threadKeyAt < activeAt)
        assertTrue("active-thread check happens before notify", activeAt < notifyAt)
        assertTrue("markRead happens before notify (active path returns before posting)", markReadAt < notifyAt)
        assertTrue("suppression returns before notify", fn.substring(activeAt, notifyAt).contains("return"))
    }

    @Test
    fun warnNoticeIsNeverAFailureNotice() {
        val fn = noticeBody()
        assertTrue(
            "Warn notice signature takes no failureNotice exemption",
            fn.startsWith("context: Context, subscriptionId: Int, sender: String?, listName: String)"),
        )
        assertFalse(
            "Warn notice never assigns a failure exemption",
            fn.contains("failureNotice = true"),
        )
        assertTrue("suppression gate keys on sender only", fn.contains("if (sender != null)"))
    }

    @Test
    fun blockedBranchReturnsBeforeWarnNoticeBranch() {
        val source = readSource()
        val blockedAt = source.indexOf("SMS_SCREENED category=blocked")
        val warnBranchAt = source.indexOf("if (screened.warnListName != null) {")
        assertTrue("blocked decision logged", blockedAt >= 0)
        assertTrue("Warn branch present", warnBranchAt >= 0)
        assertTrue("blocked branch returns before the Warn notice branch", blockedAt < warnBranchAt)
    }

    @Test
    fun warnDecisionPersistedFailOpenForBanner() {
        val source = readSource()
        val branch = source.substringAfter("if (screened.warnListName != null) {")
            .substringBefore("\n        // Alert mode from the same persisted setting")
        assertTrue("delivery records the persisted AllowWithWarn decision", branch.contains("TextsWarnBannerStore.record("))
        assertTrue("record keyed by carrierThreadKey(subscriptionId, sender)", branch.contains("carrierThreadKey("))
        assertTrue("record carries the warn list name", branch.contains("screened.warnListName"))
        assertTrue("record carries the decision-state version", branch.contains("warnVersion?.value"))
        assertTrue("banner persistence is fail-open", branch.contains("TEXTS_WARN_BANNER category=failed"))
        assertTrue("notice still posted first", branch.indexOf("postTextsWarnNotice(") < branch.indexOf("TextsWarnBannerStore.record("))
    }

    @Test
    fun warnListNameGuardRequiresAllowWithWarnOutcome() {
        val source = readSource()
        val guard = source.substringAfter("val warnListName = when {")
            .substringBefore("return SmsScreeningResult(outcome, warnListName)")
        assertTrue("scan action must be Warn", guard.contains("TextsListAction.Warn"))
        assertTrue("outcome must be AllowWithWarn", guard.contains("ScreeningOutcome.AllowWithWarn"))
        assertTrue("scan list name must be non-null", guard.contains("scan.warnListName == null -> null"))
    }
}
