package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1159 carrier arrival shapes beside CarrierSmsArrivalSuppressionWiringTest:
 * the suppressed branch is the only read-marking one, the visibility comes from
 * exactly the SIP/voip.ms predicate (callCoordinator.activeMessageThreadKey ==
 * arriving thread, null while the activity is stopped behind Home/lock, #1155),
 * every other arrival falls through to today's notification and stays unread,
 * and every carrier arrival path (SMS text, MMS picture, MMS download-failure
 * exempt) still routes through the single postCarrierAlert.
 */
class CarrierActiveSuppressionShapesWiringTest {

    private fun source(relative: String): String =
        listOf(File("src/$relative"), File("app/src/$relative"))
            .first { it.exists() }
            .readText()

    private val runtime = source(
        "main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"
    )

    private fun postCarrierAlertBody(): String =
        runtime.substringAfter("internal fun postCarrierAlert(")
            .substringBefore("internal fun postCarrierSendResult(")

    @Test
    fun suppressedBranchIsTheOnlyReadMarkingBranch() {
        val fn = postCarrierAlertBody()
        val guardAt = fn.indexOf("!failureNotice && activeThreadKey == threadKey")
        assertTrue("suppression guard must exist", guardAt >= 0)
        val markReads = Regex("CarrierSmsHistoryHolder.markRead\\(").findAll(fn).toList()
        assertEquals("exactly one read-marking call site in postCarrierAlert", 1, markReads.size)
        val markAt = markReads.first().range.first
        val returnAt = fn.indexOf("return false", markAt)
        assertTrue(
            "markRead lives inside the suppressed branch before its return",
            guardAt < markAt && markAt < returnAt
        )
        // The notification path (fall-through after the branch returns) must not
        // mark anything read: a backgrounded or other-thread arrival stays unread.
        val notifyAt = fn.indexOf("manager.notify(")
        val fallThrough = fn.substring(returnAt, notifyAt)
        assertFalse(
            "notify path must not mark read (stays unread)",
            fallThrough.contains("CarrierSmsHistoryHolder.markRead")
        )
    }

    @Test
    fun visibilityIsTheSipCoordinatorActiveThreadPredicate() {
        val fn = postCarrierAlertBody()
        // Exactly the SIP/voip.ms #1156 predicate shape: the coordinator's
        // active thread key equals the arriving thread key. It is null while the
        // activity is stopped (#1155), so behind Home/lock the equality fails and
        // today's notification path runs.
        assertTrue(
            "visibility must read callCoordinator.activeMessageThreadKey",
            fn.contains("callCoordinator?.activeMessageThreadKey")
        )
        assertTrue(
            "suppression compares the coordinator key against the arriving threadKey",
            fn.contains("activeThreadKey == threadKey")
        )
        // threadKey is computed before the check so the comparison is meaningful.
        val threadKeyAt = fn.indexOf("carrierThreadKey(")
        val guardAt = fn.indexOf("!failureNotice && activeThreadKey == threadKey")
        assertTrue("threadKey computed before the active-thread check", threadKeyAt < guardAt)
    }

    @Test
    fun otherThreadArrivalKeepsTodaysNotification() {
        val fn = postCarrierAlertBody()
        val guardAt = fn.indexOf("!failureNotice && activeThreadKey == threadKey")
        val notifyAt = fn.indexOf("manager.notify(")
        assertTrue("guard must exist", guardAt >= 0)
        assertTrue("notification post must exist after the guard", notifyAt > guardAt)
        // The guard is the equality only; when it fails (null key, another
        // thread) execution reaches the notification below unchanged.
        val between = fn.substring(guardAt, notifyAt)
        assertEquals(
            "no second suppression return between guard and notify",
            1,
            Regex("return false").findAll(between).count()
        )
    }

    @Test
    fun smsArrivalRoutesThroughPostCarrierAlertWithoutFailureNotice() {
        // The SMS arrival alert (failureNotice defaults to false) so suppression
        // applies to plain SIM texts exactly as to picture messages. A WARN-listed
        // text posts through the warn-aware helper, still without failureNotice
        // (#1391); every other arrival keeps today's five-arg call (asserted by
        // the null branch below).
        assertTrue(
            "WARN SMS arrival must call postCarrierAlert without failureNotice",
            runtime.contains(
                "postCarrierAlert(context, message.key.subscriptionId, message.key.sender, message.displayName, message.body, spamListName = listName)"
            )
        )
        assertTrue(
            "plain SMS arrival must call postCarrierAlert without failureNotice",
            runtime.contains(
                "postCarrierAlert(context, it.key.subscriptionId, it.key.sender, it.displayName, it.body)"
            )
        )
    }

    @Test
    fun mmsPictureArrivalRoutesThroughAlertWithoutFailureNotice() {
        val mmsLive = source(
            "main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt"
        )
        val start = mmsLive.indexOf("\"org.evensteven.phone.MMS_FETCHED\" ->")
        val end = mmsLive.indexOf("val ackOverride = ackSenderOverride", start)
        assertTrue("missing fetched-message branch or acknowledgement", start >= 0 && end > start)
        val fetched = mmsLive.substring(start, end)
        assertTrue(
            "MMS picture arrival must alert with the default failureNotice=false",
            fetched.contains(
                "alert(c, sub, from, people, words.ifBlank { c.getString(R.string.messages_mms_picture_message) }, screening = screening)"
            )
        )
        assertFalse(
            "picture arrival must not pass failureNotice=true",
            fetched.contains("failureNotice = true")
        )
    }

    @Test
    fun failureNoticeDefaultsToFalsePinSuppressionEligible() {
        // Checker D1 hardening: flipping either default would exempt every
        // SMS/picture arrival from suppression while the routing pins above
        // still passed. Pin both signature defaults verbatim.
        assertTrue(
            "postCarrierAlert failureNotice must default to false",
            runtime.contains("failureNotice: Boolean = false")
        )
        val mmsLive = source(
            "main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt"
        )
        assertTrue(
            "MmsLive.alert failureNotice must default to false",
            mmsLive.contains(
                "private fun alert(c: Context, sub: Int, from: String, people: List<String>, body: String, failureNotice: Boolean = false, screening: MmsScreening = MmsScreening.NORMAL)"
            )
        )
    }
}
