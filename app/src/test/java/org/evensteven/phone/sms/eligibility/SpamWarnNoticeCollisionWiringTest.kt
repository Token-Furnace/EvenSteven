package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1391 red-first pins: a text from a listed number set to Warn must leave ONE
 * notification that shows the text and says it may be spam, with the name of the
 * list, in the app's language. Today the warn notice
 * (`postTextsWarnNotice`, AndroidSmsDeliveryRuntime.kt:334) is posted first and
 * the ordinary carrier arrival alert (`postCarrierSmsAlert`, :487) then replaces
 * it in the same notification slot, because both funnel into `postCarrierAlert`
 * (:491) which files every notice under (tag = threadKey, id =
 * threadKey.hashCode()) (:519-522, :586) for the same subscriptionId + sender.
 *
 * Harness notes (#1391): the delivery entry point is
 * SmsDeliveryEligibilityReceiver.onReceive -> receive() -> intake.accept() ->
 * IntakeOutcome.Complete -> delivery(context, complete) (= ::deliverOnAndroid,
 * SmsCompleteMessageIntake.kt:332,417). Notifications are posted through
 * NotificationManager.notify inside postCarrierAlert (:586). On the host JVM
 * the repo has no Robolectric (FINDINGS.md "Why androidTest (not Robolectric)")
 * and the SDK stubs cannot be faked for this path: Context.getSystemService
 * (Class) and Context.getString are final, and android.app.NotificationManager's
 * constructor is package-private (SDK 36), so a test cannot intercept or fake
 * the notify call; the repo's own notification tests are therefore source-wiring
 * pins (precedent: CarrierSmsArrivalSuppressionWiringTest,
 * CarrierActiveSuppressionShapesWiringTest). These pins fail on current main
 * (red) and must go green with the #1391 fix; they assert the source wiring of
 * the one-notice contract, not Android's notification runtime.
 *
 * RED today: all four tests fail on origin/main ec1663975.
 */
class SpamWarnNoticeCollisionWiringTest {

    private fun source(relative: String): String =
        listOf(File("src/$relative"), File("app/src/$relative"))
            .first { it.exists() }
            .readText()

    private val runtime = source(
        "main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"
    )

    private fun warnNoticeFun(): String =
        runtime.substringAfter(
            "private fun postTextsWarnNotice(context: Context, complete: IntakeOutcome.Complete, listName: String): Boolean {"
        ).substringBefore("\n}")

    private fun alertLambdaRegion(): String =
        runtime.substringAfter("DurableSmsDelivery(")
            .substringBefore(".deliver(complete)")

    /** Fault 3: "Possible spam (...)" is fixed English text, not a string resource. */
    @Test
    fun warnNoticeBodyMustBeLocalizedThroughAStringResource() {
        val fn = warnNoticeFun()
        assertTrue(
            "RED #1391: the warn notice body must come from a string resource (app language), " +
                "not the fixed English literal at AndroidSmsDeliveryRuntime.kt:341",
            fn.contains("R.string."),
        )
    }

    /** Done-when: the ONE notification shows the text. */
    @Test
    fun warnNoticeMustCarryTheMessageText() {
        val fn = warnNoticeFun()
        assertTrue(
            "RED #1391: the surviving warn notice must show the text body, not spam wording alone",
            fn.contains("body"),
        )
    }

    /** Fault 2: chooseListName receives list.id pairs, so the notice names the internal id. */
    @Test
    fun warnListNameMustBeTheListOfferNameNotTheInternalId() {
        val region = runtime.substringAfter("val choices = matchingLists.map")
            .substringBefore("return SmsScreeningResult(outcome, textsAction, warnListName)")
        assertTrue(
            "RED #1391: the list named in the warn notice must be offer.name (the human list " +
                "name), not the internal list.id UUID that chooseListName(choices) returns today " +
                "(AndroidSmsDeliveryRuntime.kt:273-281)",
            region.contains("offer.name"),
        )
    }

    /** Fault 1: the ordinary arrival alert replaces the warn notice in the same slot. */
    @Test
    fun ordinaryArrivalAlertMustNotReplaceTheWarnNoticeSlot() {
        val lambda = alertLambdaRegion()
        // postCarrierAlert files one notify per (threadKey, threadKey.hashCode());
        // with both funnels passing the same subscriptionId+sender the second
        // notify replaces the warn notice (AndroidSmsDeliveryRuntime.kt:521-522,586).
        assertTrue(
            "postCarrierAlert must still file by thread slot",
            runtime.contains("val notifId = threadKey.hashCode()"),
        )
        val hasOrdinary = lambda.contains("postCarrierSmsAlert(context, complete)")
        val warnAware = listOf("AllowWithWarn", "warnListName", "postTextsWarnNotice", "Warn")
            .any { lambda.contains(it) }
        assertTrue(
            "RED #1391: a warn-listed delivery must not file the ordinary body-only arrival " +
                "alert into the warn notice's slot, or must suppress it warn-aware; today the " +
                "postSavedAlert lambda posts postCarrierSmsAlert (:153) unconditionally and it " +
                "replaces postTextsWarnNotice (:133) at once in the same (threadKey, " +
                "threadKey.hashCode()) slot",
            !hasOrdinary || warnAware,
        )
    }
}
