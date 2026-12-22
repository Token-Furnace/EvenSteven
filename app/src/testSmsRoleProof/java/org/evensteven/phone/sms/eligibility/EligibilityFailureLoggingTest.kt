package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4 no-silent-text-failure pins for the SMS-role eligibility layer
 * (proposed tests 11 and 13 in the lead hunt, suspects S24/S26):
 *
 *  - S26 (the documented deferred gap, `docs/SMS-ROLE-DUTIES.md:42`):
 *    the delivery receiver's `catch (RuntimeException)` swallowed intake
 *    and delivery failures with no category logged, and a saturated
 *    worker dropped the intake with no trace at all.
 *  - S24: `MmsLive.retryKnown`/`retryRow` swallowed provider errors in
 *    bare `runCatching` blocks, so a failed picture-download retry left
 *    no category trace (auto-retries stay owner-quiet, but never
 *    trace-free).
 *
 * Source pins (repo precedent: EngineSwitchSynchronizationTest) because
 * both sites drive Android receivers/ContentResolvers with no host-JVM
 * harness in this source set. The behavioural half of the deferred item
 * (DurableSmsDelivery alert-post failures) is pinned behaviourally in
 * [DurableSmsDeliveryRoleLossAttributionTest].
 */
class EligibilityFailureLoggingTest {

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun receiverSwallowLogsCategory() {
        val source = readSource("SmsCompleteMessageIntake.kt")
        val receiver = source.substringAfter("class SmsDeliveryEligibilityReceiver")
        assertTrue(
            "the receiver RuntimeException catch must log its failure category (SMS-ROLE-DUTIES deferred item)",
            receiver.contains("RECEIVER_EXCEPTION category=receiver")
        )
        assertTrue(
            "the receiver rejection branch must log its failure category instead of silently dropping the intake",
            receiver.contains("RECEIVER_REJECTED category=receiver")
        )
        assertTrue(
            "receiver failure lines must carry only the exception category, never payload",
            receiver.contains("error=${'$'}{e.javaClass.simpleName}")
        )
    }

    @Test
    fun autoRetryProviderErrorLogsCategory() {
        val source = readSource("MmsLive.kt")
        val retryKnown = source
            .substringAfter("private fun retryKnown(")
            .substringBefore("fun retryRow(")
        assertTrue(
            "retryKnown provider errors must log their category instead of being swallowed silently",
            retryKnown.contains("onFailure") && retryKnown.contains("RETRY_KNOWN category=")
        )
        val retryRow = source
            .substringAfter("fun retryRow(")
            .substringBefore("fun retryPending(")
        assertTrue(
            "retryRow provider errors must log their category instead of being swallowed silently",
            retryRow.contains("onFailure") && retryRow.contains("RETRY_ROW category=")
        )
    }
}
