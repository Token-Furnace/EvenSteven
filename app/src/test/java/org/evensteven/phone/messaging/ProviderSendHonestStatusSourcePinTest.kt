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
 *  - SIP-MESSAGE intake: account-scoped row id, and nothing announced for
 *    a text that is already stored. Behaviour: SipMessageIntakeTest.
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
            .substringAfter("private fun deliver(message: VoipMessage, handOver: () -> Unit)")
            .substringBefore("private fun outgoing(message: VoipMessage)")

        assertTrue(
            "deliver must not silently return when the line has no source",
            !deliver.contains("portOf(message.accountId) ?: return", ignoreCase = true),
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

    /** UNKNOWN may have reached the peer: a double tap whose first try ends UNKNOWN must not send again. */
    @Test
    fun retryIsForFailedMessagesOnly() {
        val retry = readSource("ProviderMessageService.kt")
            .substringAfter("fun retry(messageId: String)")
            .substringBefore("fun forget(")
        assertTrue(
            retry.contains(
                "message.status != VoipMessageStatus.FAILED && message.status != VoipMessageStatus.REJECTED"
            )
        )
        assertFalse(retry.contains("VoipMessageStatus.UNKNOWN"))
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

    /** Before that, an old conversation is not found and a delivery report for an old text is dropped. */
    @Test
    fun noSyncBeforeTheOldTextsAreCopied() {
        val sync = readSource("ProviderMessageService.kt").substringAfter("private fun syncAll() {").substringBefore("\n    }")
        val wait = sync.indexOf("repository.awaitFirstImport()")
        assertTrue(wait >= 0 && wait < sync.indexOf("for (accountId in accounts())"))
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
        assertTrue(intake.contains("repository.receiveSipText("))
        val keep = readSource("VoipMessageRepository.kt").substringAfter("private fun keepSipTextLocked(")
        assertTrue(
            "SIP intake must recognise an already-stored messageId before announcing again",
            keep.contains("SipMessageIntake.newRowId(text.accountId, text.messageId) { getMessage(it) }"),
        )
    }

    /** #757: the resend of a rejected text must be a new attempt at the relay, not a repeat it answers from memory. */
    @Test
    fun resendOfARejectedMessageIsMarkedAsRetry() {
        val outgoing = readSource("ProviderMessageService.kt").substringAfter("private fun outgoing(message: VoipMessage)")
        assertTrue(outgoing.substringBefore("/**").contains("|| message.status == VoipMessageStatus.REJECTED,"))
    }
}
