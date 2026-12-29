package org.evensteven.phone.voicemail

import org.evensteven.voicemail.omtp.VvmImapClient

/** One mailbox namespace: which server, which mailbox, which UIDVALIDITY (RFC 3501 section 2.3.1.1). */
data class MailboxRef(val host: String, val port: Int, val mailbox: String, val uidValidity: Long) {
    fun messageId(uid: Long) = MessageId(this, uid)

    fun serialize(): String =
        listOf(host, port.toString(), mailbox, uidValidity.toString()).joinToString("\u001f")

    companion object {
        fun parse(text: String?): MailboxRef? {
            if (text.isNullOrEmpty()) return null
            val parts = text.split("\u001f")
            if (parts.size != 4) return null
            return runCatching { MailboxRef(parts[0], parts[1].toInt(), parts[2], parts[3].toLong()) }
                .getOrNull()
        }
    }
}

/**
 * One message slot in one mailbox namespace: server + mailbox + UIDVALIDITY + UID. Two servers number
 * the same messages differently, so the number alone never identifies a message across servers.
 */
data class MessageId(val mailbox: MailboxRef, val uid: Long)

/**
 * Finds the saved messages again in a mailbox that numbers them differently: the server's new number to
 * the saved message, so that nothing is fetched twice. The Message-ID decides where both sides know it.
 * A message saved without one is matched by its arrival second, when only one on each side has it.
 * Whatever is in doubt is left out and fetched again.
 */
internal fun matchMoved(
    saved: List<SavedVoicemail>,
    arrivals: Map<Long, VvmImapClient.Arrival>,
): Map<Long, SavedVoicemail> {
    fun <K> only(keys: Map<Long, K?>): Map<K, Long> =
        keys.entries.filter { it.value != null }.groupBy({ it.value!! }, { it.key }).filterValues { it.size == 1 }.mapValues { it.value[0] }
    val byId = only(arrivals.mapValues { it.value.messageId.ifEmpty { null } })
    val bySecond = only(arrivals.mapValues { parseInternalDate(it.value.internalDate) })
    val savedIds = saved.groupingBy { it.messageId }.eachCount()
    val savedSeconds = saved.groupingBy { it.receivedAtMs }.eachCount()
    val result = mutableMapOf<Long, SavedVoicemail>()
    for (message in saved) {
        val id = message.messageId
        val uid = if (id != null) {
            byId[id]?.takeIf { savedIds[id] == 1 }
        } else {
            bySecond[message.receivedAtMs]?.takeIf { savedSeconds[message.receivedAtMs] == 1 }
        }
        if (uid != null && uid !in result) result[uid] = message
    }
    return result
}

/**
 * Re-attaches saved operations (pending deletes, unconfirmed heard marks) to the right messages after
 * the mailbox moved to another server that numbers the same messages differently. Matching is by
 * recording, never by number: old numbers are dropped when nothing matches, and the returned map
 * pairs old uid with the fresh uid of the same logical message.
 */
fun reattachByRecording(
    saved: List<SavedVoicemail>,
    fresh: List<SavedVoicemail>,
    pending: Set<Long>,
    sameRecording: (SavedVoicemail, SavedVoicemail) -> Boolean,
): Map<Long, Long> {
    val result = mutableMapOf<Long, Long>()
    for (old in saved) {
        if (old.uid !in pending && !old.heardNotSent) continue
        val target =
            fresh.firstOrNull { freshOne -> sameRecording(old, freshOne) && freshOne.uid !in result.values }
                ?: continue
        result[old.uid] = target.uid
    }
    return result
}
