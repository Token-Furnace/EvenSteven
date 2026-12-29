package org.evensteven.phone.voicemail

import java.io.File
import kotlin.math.abs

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
 * The saved message (first) and the server's message (second) that hold the same recording, by number,
 * after the mailbox moved to another server or was renumbered. Only a pair that is the one possibility
 * on both sides counts: in any doubt nothing is paired, so nothing is deleted or marked for it.
 */
internal fun pairRecordings(
    saved: List<SavedVoicemail>,
    fresh: List<SavedVoicemail>,
    same: (SavedVoicemail, SavedVoicemail) -> Boolean,
): Map<Long, Long> {
    val candidates = saved.map { old -> old.uid to fresh.filter { same(old, it) }.map { it.uid } }
    val claims = candidates.flatMap { it.second }.groupingBy { it }.eachCount()
    return candidates.filter { (_, uids) -> uids.size == 1 && claims[uids[0]] == 1 }.associate { (old, uids) -> old to uids[0] }
}

/**
 * The same message only when the recording itself is the same, byte for byte. Neither the number, the
 * arrival second nor the Message-ID is enough: two servers number differently, two callers can leave a
 * message in the same second, and a carrier can give two messages one Message-ID. TELUS keeps a
 * recording's exact bytes on both of its servers, while the arrival can differ by a second.
 */
internal fun sameRecording(old: SavedVoicemail, fresh: SavedVoicemail, audio: (SavedVoicemail) -> File?): Boolean {
    if (old.caller != fresh.caller || old.durationSeconds != fresh.durationSeconds) return false
    if (old.messageId != null && fresh.messageId != null) {
        if (old.messageId != fresh.messageId) return false
    } else if (abs(old.receivedAtMs - fresh.receivedAtMs) > ARRIVAL_SLACK_MS) {
        return false
    }
    val previous = audio(old) ?: return false
    val current = audio(fresh) ?: return false
    return previous.length() == current.length() && previous.readBytes().contentEquals(current.readBytes())
}

private const val ARRIVAL_SLACK_MS = 2_000L
