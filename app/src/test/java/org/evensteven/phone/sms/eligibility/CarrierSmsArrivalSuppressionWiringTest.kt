package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1159 source-wiring pins for carrier arrival suppression: a SIM text for
 * the conversation on screen is marked read without a notification, while
 * the non-active path (another thread, or the activity stopped behind
 * Home/the lock screen, #1155) still posts.
 *
 *  - postCarrierAlert computes threadKey before the active-thread check.
 *  - if active key == threadKey and not a failure notice: markRead and
 *    return false without notify.
 *  - notify only on the non-active path.
 *  - MMS download-failure notices are exempt (failureNotice) and always post.
 *  - Mms still routes through the single postCarrierAlert (existing
 *    MmsLiveWiringTest already pins count == 1).
 */
class CarrierSmsArrivalSuppressionWiringTest {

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
            // #1147's refused-text notice helper sits between the two on
            // this branch; the pin counts only postCarrierAlert's own notify.
            .substringBefore("internal fun postRefusedSmsAlert(")

    @Test
    fun activeThreadSuppressesNotificationAndMarksRead() {
        val fn = postCarrierAlertBody()
        val threadKeyAt = fn.indexOf("carrierThreadKey(")
        val activeAt = fn.indexOf("activeMessageThreadKey")
        val markReadAt = fn.indexOf("CarrierSmsHistoryHolder.markRead(")
        val notifyAt = fn.indexOf("manager.notify(")

        assertTrue("threadKey must be computed", threadKeyAt >= 0)
        assertTrue("active-thread key must be consulted", activeAt >= 0)
        assertTrue("active path must mark the thread read", markReadAt >= 0)
        assertTrue("notification post must exist", notifyAt >= 0)

        assertTrue(
            "threadKey computed before active-thread check",
            threadKeyAt < activeAt
        )
        assertTrue(
            "active-thread check happens before notify",
            activeAt < notifyAt
        )
        assertTrue(
            "markRead happens before notify (active path returns before posting)",
            markReadAt < notifyAt
        )

        // The active-key branch must return false without falling through to notify.
        val activeToNotify = fn.substring(activeAt, notifyAt)
        assertTrue(
            "active-thread path returns false (no notify)",
            activeToNotify.contains("return false")
        )
        // Guard: the comparison is against the computed threadKey.
        assertTrue(
            "active-thread check compares against threadKey",
            fn.substring(activeAt, activeAt + 200).contains("threadKey")
        )
    }

    @Test
    fun nonActivePathStillPostsNotification() {
        val fn = postCarrierAlertBody()
        val notifyAt = fn.indexOf("manager.notify(")
        assertTrue("notify still present for non-active path", notifyAt >= 0)
        // Exactly one notify call in postCarrierAlert (the real post).
        val notifyCount = Regex("""manager\.notify\(""").findAll(fn).count()
        assertEquals("single notify call site in postCarrierAlert", 1, notifyCount)
    }

    @Test
    fun downloadFailureNoticeIsNeverSuppressed() {
        val fn = postCarrierAlertBody()
        assertTrue(
            "guard must exempt failure notices",
            fn.contains("!failureNotice && activeThreadKey == threadKey")
        )
        val mms = source("main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt")
        val failure = mms
            .substringAfter("private fun notifyDownloadFailed(")
            .substringBefore("private fun retryKnown(")
        assertTrue(
            "download-failure alert must pass failureNotice = true",
            failure.contains("failureNotice = true")
        )
        assertTrue(
            "alert() must forward the failure flag to postCarrierAlert",
            mms.contains("postCarrierAlert(c, sub, people.joinToString(\";\") { shown(c, it) }, shown(c, from), body, failureNotice, spamListName = screening.warning)")
        )
    }

    @Test
    fun mmsStillUsesSinglePostCarrierAlertEntryPoint() {
        // Complements MmsLiveWiringTest.everyAlertPassesTheSavedSendersRule()
        // which pins count == 1 in MmsLive.kt. This pins the shared entry point
        // is the one that owns the suppression (so MMS gets it for free).
        val mms = source("main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt")
        assertEquals(
            "MMS must still route through the single postCarrierAlert",
            1,
            Regex("""postCarrierAlert\(""").findAll(mms).count()
        )
    }
}
