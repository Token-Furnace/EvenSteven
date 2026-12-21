package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.smsprovider.OutgoingSmsMessageRollup

/**
 * Maps a whole-message carrier dispatch rollup to the VoIP message status the
 * Messages UI understands. Pure and total; no UI or dispatcher state is read.
 *
 * The mapping is deliberately conservative. A rollup is an aggregate, so it
 * can never prove that *nothing* was accepted by the carrier; therefore it
 * never maps to [VoipMessageStatus.FAILED] or [VoipMessageStatus.REJECTED],
 * the statuses the UI offers a verbatim resend for ([MessageItemUi.canRetry]).
 *
 * | rollup | status | why |
 * |---|---|---|
 * | [OutgoingSmsMessageRollup.COMPLETE] | [VoipMessageStatus.SENT] | every part was carrier-accepted. The rollup promises acceptance, not delivery, so DELIVERED stays reserved for an actual delivery report ([OutgoingSmsState.messageAwaitingDelivery] distinguishes it). |
 * | [OutgoingSmsMessageRollup.IN_PROGRESS] | [VoipMessageStatus.SENDING] | at least one part queued/sending (or none queued yet). The rollup cannot distinguish QUEUED from SENDING; both are in flight and neither is retryable. |
 * | [OutgoingSmsMessageRollup.HAS_UNKNOWN] | [VoipMessageStatus.UNKNOWN] | an UNKNOWN part may already have been accepted; it must never be resent. |
 * | [OutgoingSmsMessageRollup.PARTIAL_FAILURE] | [VoipMessageStatus.UNKNOWN] | settled but at least one part FAILED while others were accepted: a verbatim resend of the whole message would duplicate the accepted parts. |
 * | [OutgoingSmsMessageRollup.SUBSCRIPTION_LOST] | [VoipMessageStatus.UNKNOWN] | definitive for the subscription (retained parts stay under the original id and the draft is retained for a fresh explicit send), but not for the message: parts sent before the loss may already be accepted, so a verbatim resend is unsafe too. Callers that need the exact reason keep the original rollup. |
 *
 * SUBSCRIPTION_LOST is the debatable one: if it could only happen before any
 * part was dispatched it would be safe to show FAILED, but the state machine
 * allows SENT parts to coexist with it, so UNKNOWN is the fail-closed choice.
 */
fun OutgoingSmsMessageRollup.toVoipMessageStatus(): VoipMessageStatus = when (this) {
    OutgoingSmsMessageRollup.COMPLETE -> VoipMessageStatus.SENT
    OutgoingSmsMessageRollup.PARTIAL_FAILURE -> VoipMessageStatus.UNKNOWN
    OutgoingSmsMessageRollup.HAS_UNKNOWN -> VoipMessageStatus.UNKNOWN
    OutgoingSmsMessageRollup.IN_PROGRESS -> VoipMessageStatus.SENDING
    OutgoingSmsMessageRollup.SUBSCRIPTION_LOST -> VoipMessageStatus.UNKNOWN
}
