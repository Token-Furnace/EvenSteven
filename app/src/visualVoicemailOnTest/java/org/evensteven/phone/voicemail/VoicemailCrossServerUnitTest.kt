package org.evensteven.phone.voicemail

import org.evensteven.voicemail.omtp.VvmImapClient
import org.evensteven.voicemail.testkit.ScriptedMailbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two servers number the same messages differently; deletes, heard marks and undo windows must stay
 * attached to the right message across the move, never by number alone. Made-up values only.
 */
class VoicemailCrossServerUnitTest {

    private fun rows(server: ScriptedMailbox, client: VvmImapClient): List<SavedVoicemail> {
        val flags = client.listFlags()
        return flags.keys.map { uid ->
            val fetched = client.fetchMessage(uid)
            SavedVoicemail(
                uid = uid,
                caller = fetched.voicemail.from?.let { org.evensteven.phone.voicemail.callerNumber(it) },
                receivedAtMs = org.evensteven.phone.voicemail.parseInternalDate(fetched.internalDate) ?: 0L,
                durationSeconds = fetched.voicemail.durationSeconds,
                heard = false,
                heardNotSent = false,
                audioFile = null,
            )
        }
    }

    private fun sameRecording(left: SavedVoicemail, right: SavedVoicemail): Boolean =
        left.caller == right.caller && left.receivedAtMs == right.receivedAtMs &&
            left.durationSeconds == right.durationSeconds

    @Test
    fun twoServersNumberingDifferentlyReattachByRecordingNotByNumber() {
        val a = ScriptedMailbox()
        val b = ScriptedMailbox()
        try {
            val mailA1 = ScriptedMailbox.Mail(ScriptedMailbox.Companion.voiceMail(from = "5550001111@vvm.example.net", seconds = "7"), emptyList(), "7-Dec-2026 10:00:00 +0000")
            val mailA2 = ScriptedMailbox.Mail(ScriptedMailbox.Companion.voiceMail(from = "5550002222@vvm.example.net", seconds = "5"), emptyList(), "8-Dec-2026 11:00:00 +0000")
            val mailA3 = ScriptedMailbox.Mail(ScriptedMailbox.Companion.voiceMail(from = "5550003333@vvm.example.net", seconds = "9"), emptyList(), "9-Dec-2026 12:00:00 +0000")
            a.messages[1] = mailA1
            a.messages[2] = mailA2
            a.messages[3] = mailA3
            // The same three messages on another server, numbered differently.
            b.messages[5] = mailA1
            b.messages[7] = mailA2
            b.messages[9] = mailA3
            b.uidValidity = 1_700_000_099L

            val clientA = client(a)
            clientA.connectAndAuthenticate()
            clientA.selectInbox()
            val saved = rows(a, clientA)
            clientA.close()
            val clientB = client(b)
            clientB.connectAndAuthenticate()
            clientB.selectInbox()
            val fresh = rows(b, clientB)
            clientB.close()

            assertEquals("two servers, same messages", listOf(1L, 2L, 3L), saved.map { it.uid }.sorted())
            assertEquals("renumbered", listOf(5L, 7L, 9L), fresh.map { it.uid }.sorted())
            val second = saved.first { it.caller == "5550002222" }
            val pending = setOf(second.uid)

            val matched = pairRecordings(saved, fresh) { l, r -> sameRecording(l, r) }.filterKeys { it in pending }
            assertEquals("the deleted message re-attaches to its own recording, not its old number", setOf(7L), matched.values.toSet())
            assertEquals(setOf(second.uid), matched.keys)
            assertTrue("the wrong messages stay untouched", matched.values.none { it == 5L || it == 9L })
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun anUnmatchedOldNumberIsNeverSentAcrossServers() {
        val refA = MailboxRef("imap.a.example.invalid", 143, "INBOX", 1L)
        val refB = MailboxRef("imap.b.example.invalid", 143, "INBOX", 1L)
        assertFalse("another server is a different namespace even with the same UIDVALIDITY", refA == refB)
        val saved = listOf(SavedVoicemail(2, "5550002222", 1000L, 5, false, true, null))
        val fresh = listOf(SavedVoicemail(9, "5550009999", 9999L, 5, false, false, null))
        val matched = pairRecordings(saved, fresh) { _, _ -> false }
        assertTrue("nothing matches: the old number is dropped, never sent", matched.isEmpty())
    }

    @Test
    fun anUnconfirmedHeardMarkFollowsItsRecordingAcrossTheMove() {
        val saved = listOf(
            SavedVoicemail(1, "5550001111", 1000L, 7, false, true, null),
            SavedVoicemail(2, "5550002222", 2000L, 5, false, false, null),
        )
        val fresh = listOf(
            SavedVoicemail(5, "5550001111", 1000L, 7, false, false, null),
            SavedVoicemail(7, "5550002222", 2000L, 5, false, false, null),
        )
        val matched = pairRecordings(saved, fresh) { l, r -> sameRecording(l, r) }
        assertEquals(mapOf(1L to 5L, 2L to 7L), matched)
    }

    @Test
    fun mailboxRefSurvivesASerializeRoundTrip() {
        val ref = MailboxRef("imap.example.invalid", 993, "INBOX", 1_700_000_001L)
        assertEquals(ref, MailboxRef.parse(ref.serialize()))
        assertEquals(ref.messageId(7), MessageId(ref, 7))
        assertEquals(null, MailboxRef.parse(""))
        assertEquals(null, MailboxRef.parse("onlyone"))
    }

    private fun client(server: ScriptedMailbox) = VvmImapClient(
        VvmImapClient.Config(
            "127.0.0.1", server.port, server.user, server.password,
            VvmImapClient.TlsPolicy.STARTTLS_IF_OFFERED, null, 5_000, 5_000, null, null,
        ),
    )

    private fun row(uid: Long, id: String?, at: Long = 1_766_066_400_000L) =
        SavedVoicemail(uid, "5550001111", at, 7, heard = false, heardNotSent = false, audioFile = "$uid", messageId = id)

    /** [audio] gives each number's recording as text. */
    private fun pairs(saved: List<SavedVoicemail>, fresh: List<SavedVoicemail>, audio: Map<Long, String>): Map<Long, Long> {
        val dir = java.nio.file.Files.createTempDirectory("recordings").toFile()
        try {
            audio.forEach { (uid, text) -> java.io.File(dir, "$uid").writeText(text) }
            return pairRecordings(saved, fresh) { a, b ->
                sameRecording(a, b) { java.io.File(dir, it.audioFile!!).takeIf(java.io.File::isFile) }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun onlyTheRecordingSaysWhichMessageItIs() {
        // The same second, or the same Message-ID, with another recording is another message.
        assertTrue(pairs(listOf(row(1, null)), listOf(row(5, "<a@x>")), mapOf(1L to "abc", 5L to "xyz")).isEmpty())
        assertTrue(pairs(listOf(row(1, "<a@x>")), listOf(row(5, "<a@x>")), mapOf(1L to "abc", 5L to "xyz")).isEmpty())
        assertEquals(mapOf(1L to 5L), pairs(listOf(row(1, null)), listOf(row(5, "<a@x>")), mapOf(1L to "abc", 5L to "abc")))
        // TELUS: the arrival second moves by one between its servers.
        assertEquals(
            mapOf(1L to 5L),
            pairs(listOf(row(1, null)), listOf(row(5, null, 1_766_066_399_000L)), mapOf(1L to "abc", 5L to "abc")),
        )
        // The same words at another time, or under another Message-ID, are another message.
        assertTrue(pairs(listOf(row(1, null)), listOf(row(5, null, 1_766_066_460_000L)), mapOf(1L to "abc", 5L to "abc")).isEmpty())
        assertTrue(pairs(listOf(row(1, "<a@x>")), listOf(row(5, "<b@x>")), mapOf(1L to "abc", 5L to "abc")).isEmpty())
        // A recording that is not there proves nothing.
        assertTrue(pairs(listOf(row(1, "<a@x>")), listOf(row(5, "<a@x>")), mapOf(5L to "abc")).isEmpty())
    }

    @Test
    fun aMessageIdSharedByTwoRecordingsPairsEachWithItsOwn() {
        val saved = listOf(row(1, "<a@x>"), row(2, "<a@x>"))
        for (fresh in listOf(listOf(row(5, "<a@x>"), row(6, "<a@x>")), listOf(row(6, "<a@x>"), row(5, "<a@x>")))) {
            assertEquals(mapOf(1L to 6L, 2L to 5L), pairs(saved, fresh, mapOf(1L to "abc", 2L to "xyz", 5L to "xyz", 6L to "abc")))
        }
        assertEquals(mapOf(1L to 5L), pairs(saved, listOf(row(5, "<a@x>")), mapOf(1L to "abc", 2L to "xyz", 5L to "abc")))
    }

    @Test
    fun whatCannotBeToldApartIsNeverPaired() {
        val same = mapOf(1L to "abc", 2L to "abc", 5L to "abc", 6L to "abc")
        assertTrue(pairs(listOf(row(1, "<a@x>")), listOf(row(5, "<a@x>"), row(6, "<a@x>")), same).isEmpty())
        assertTrue(pairs(listOf(row(1, "<a@x>"), row(2, "<a@x>")), listOf(row(5, "<a@x>")), same).isEmpty())
    }
}
