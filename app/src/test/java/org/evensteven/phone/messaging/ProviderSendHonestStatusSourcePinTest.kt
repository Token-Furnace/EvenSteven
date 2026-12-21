package org.evensteven.phone.messaging

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4b source pins for sites with no host-JVM harness (precedent:
 * EligibilityFailureLoggingTest): ProviderMessageService is bound to
 * the Android SQLite repository and UnifiedCallCoordinator is an
 * Android service class, so their honest-status behaviour is pinned
 * at the source seam the lead can re-check by reading.
 *
 *  - Token/source removal: ProviderMessageService.deliver must turn
 *    "no source for this line" into an explicit FAILED row plus a
 *    category log, never a silent return that leaves the message
 *    SENDING forever. (J4b fix; fails on origin/main.)
 *  - Steve case 4 scoping: the provider inbound id stored by the
 *    service is account-scoped (`relay-in:<accountId>:<providerId>`).
 *  - SIP-MESSAGE intake (RED by design): UnifiedCallCoordinator
 *    .onSipMessageReceived currently records with the bare SIP
 *    message id as the row id and announces unconditionally, so a
 *    redelivered SIP MESSAGE (same messageId) updates one row but
 *    posts a second notification, and the same messageId on another
 *    account collides with the first account's row. The pin below
 *    encodes the required behaviour and is expected to FAIL until
 *    that intake is guarded/scoped; see FINDINGS.md defect D-SIP.
 */
class ProviderSendHonestStatusSourcePinTest {

    private fun readSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/messaging/$relative"),
        File("app/src/main/java/org/evensteven/phone/messaging/$relative"),
        File("src/main/java/org/evensteven/phone/service/$relative"),
        File("app/src/main/java/org/evensteven/phone/service/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun deliverWithNoSourceFailsExplicitlyInsteadOfDroppingSilently() {
        val source = readSource("ProviderMessageService.kt")
        val deliver = source
            .substringAfter("private fun deliver(message: VoipMessage)")
            .substringBefore("private fun outgoing(message: VoipMessage)")

        assertTrue(
            "deliver must not silently return when the line has no source",
            !deliver.contains("portOf(message.accountId) ?: return"),
        )
        assertTrue(
            "deliver must surface an explicit FAILED status when no source remains",
            deliver.contains("VoipMessageStatus.FAILED"),
        )
        assertTrue(
            "the no-source failure must be logged by category, without content",
            deliver.contains("category=no_source"),
        )
    }

    @Test
    fun providerInboundIdIsAccountScoped() {
        val source = readSource("ProviderMessageService.kt")
        assertTrue(
            "inbound provider ids must be scoped to the account/line",
            source.contains("\"\$INCOMING\$accountId:\$providerId\"") ||
                source.contains("INCOMING\$accountId:\$providerId"),
        )
    }

    @Test
    fun sipIntakeScopesTheRowIdToTheAccountAndAnnouncesOnce() {
        val source = readSource("UnifiedCallCoordinator.kt")
        val intake = source
            .substringAfter("override fun onSipMessageReceived(")
            .substringBefore("override fun onSipMessageStateChanged(")

        assertFalse(
            "SIP intake must not use the bare, unscoped SIP message id as the row id",
            intake.contains("externalId = messageId"),
        )
        assertTrue(
            "SIP intake must recognise an already-stored messageId before announcing again",
            intake.contains("getMessage("),
        )
    }
}
