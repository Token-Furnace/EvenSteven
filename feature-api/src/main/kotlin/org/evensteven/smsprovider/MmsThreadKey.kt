package org.evensteven.smsprovider

import java.security.MessageDigest

/**
 * Pure MMS thread identity (issue #42 residual slice).
 *
 * The key is `mms:<subscriptionId>:<hash>`, where the hash is the SHA-256
 * hex of the sorted, de-duplicated participant ids joined by a NUL byte
 * (so ambiguous concatenations such as "ab"+"c" vs "a"+"bc" cannot
 * collide). Participant order in the input therefore never matters, while
 * the participant *set* always does: a group (3+ participants) and a direct
 * thread (2) sharing one participant have different keys.
 *
 * This namespaces MMS away from the SIP thread keys in
 * `VoipMessageRepository` (`accountId|remote`): the `mms:` prefix and the
 * subscription-scoped participant hash can never equal a SIP key, and SIP
 * keys are untouched by this layer. Nothing here wires MMS into the SIP
 * repository; that integration is a separate slice.
 *
 * The key string contains only the subscription id and a hash -- never a
 * participant id -- so it is safe to print, unlike raw thread keys.
 */
data class MmsThreadKey(
    val subscriptionId: Int,
    val participantHash: String,
    val participantCount: Int,
) {
    init {
        require(subscriptionId >= 0) { "subscription id must not be negative" }
        require(participantHash.isNotBlank()) { "participant hash must not be blank" }
        require(participantCount > 0) { "participant count must be positive" }
    }

    /** Canonical `mms:<subscriptionId>:<hash>` form. */
    val value: String = "mms:$subscriptionId:$participantHash"

    /** Whether this thread has more than two participants. */
    val isGroup: Boolean
        get() = participantCount > 2

    override fun toString(): String = value

    companion object {

        /** Thread key for [participants] on [subscriptionId]. */
        fun of(subscriptionId: Int, participants: Collection<String>): MmsThreadKey {
            require(participants.isNotEmpty()) { "participants must not be empty" }
            require(participants.all { it.isNotBlank() }) {
                "participant ids must not be blank"
            }
            val distinctSorted = participants.distinct().sorted()
            val joined = distinctSorted.joinToString("\u0000")
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(joined.toByteArray(Charsets.UTF_8))
            val hash = digest.joinToString("") { byte ->
                "%02x".format(byte.toInt() and 0xFF)
            }
            return MmsThreadKey(subscriptionId, hash, distinctSorted.size)
        }

        /** Thread key of [message]'s participants on its subscription. */
        fun fromMessage(message: InboundMmsMessage): MmsThreadKey =
            of(message.subscriptionId, message.participants)
    }
}
