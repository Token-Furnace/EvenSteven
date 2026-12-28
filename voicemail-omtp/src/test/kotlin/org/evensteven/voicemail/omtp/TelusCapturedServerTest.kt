package org.evensteven.voicemail.omtp

import org.evensteven.voicemail.testkit.ScriptedMailbox
import org.evensteven.voicemail.testkit.ScriptedMailbox.Mail
import org.evensteven.voicemail.testkit.ScriptedMailbox.Reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Answers copied from the captured sessions of the server Telus runs, and one captured message with
 * every number and id replaced and the sound made silent.
 */
class TelusCapturedServerTest {
    private val captured = javaClass.getResourceAsStream("/telus/voice-message.eml")!!.readBytes()
    private val server = ScriptedMailbox().apply {
        greeting = "* OK [CAPABILITY IMAP4rev1 UIDPLUS CHILDREN NAMESPACE THREAD=ORDEREDSUBJECT " +
            "THREAD=REFERENCES SORT QUOTA IDLE ] Courier-IMAP ready."
        capability = "IMAP4rev1 UIDPLUS CHILDREN NAMESPACE THREAD=ORDEREDSUBJECT THREAD=REFERENCES SORT QUOTA IDLE "
    }

    @After fun stop() = server.close()

    private fun client() = VvmImapClient(
        VvmImapClient.Config(
            "127.0.0.1", server.port, "user", "secret",
            VvmImapClient.TlsPolicy.STARTTLS_IF_OFFERED, null, 3_000, 3_000, null, null,
        ),
    )

    @Test
    fun theCapturedMessageIsReadInFull() {
        val mail = VvmMimeParser.parse(captured)
        assertEquals("audio/amr", mail.audioMimeType())
        assertEquals(14, mail.durationSeconds())
        assertEquals(22_790, mail.audioBytes().size)
        assertEquals("#!AMR\n", String(mail.audioBytes(), 0, 6, Charsets.ISO_8859_1))
        assertTrue(mail.codecSupported())
        assertFalse(mail.isRestrictedCli())
        assertEquals("5550100100@domain.com", mail.from())
        assertEquals("vm_5550100100_20261227_1227.amr", mail.filename())
    }

    @Test
    fun loginAndListingWithNoListedLoginMethodAndAStrayNoLine() {
        server.messages[8] = Mail(captured, listOf("\\Flagged", "\\UNHEARD"))
        server.messages[34] = Mail(captured, listOf("\\Flagged", "\\Recent", "\\UNHEARD"))
        server.script = {
            if (it.startsWith("SELECT")) {
                Reply(
                    listOf(
                        "* NO Error in IMAP command received by server.",
                        "* FLAGS (\\Draft \\Answered \\Flagged \\Deleted \\Seen \\Recent)",
                        "* OK [PERMANENTFLAGS (\\Draft \\Answered \\Flagged \\Deleted \\Seen)] Limited",
                        "* 25 EXISTS",
                        "* 0 RECENT",
                        "* OK [UIDVALIDITY 1700000001] Ok",
                        "* OK [MYRIGHTS \"acdilrsw\"] ACL",
                        "{tag} OK [READ-WRITE] Ok",
                    ),
                )
            } else {
                null
            }
        }
        client().use {
            it.connectAndAuthenticate()
            assertEquals(1_700_000_001L, it.selectInbox())
            val flags = it.listFlags()
            assertEquals(setOf(8L, 34L), flags.keys)
            assertFalse(isHeard(flags.getValue(34), serverUsesUnheardFlag = true))
            assertEquals(22_790, it.fetchMessage(34).voicemail().audioBytes().size)
        }
        assertTrue("METADATA is not offered, so nothing is set", server.sent("SETMETADATA").isEmpty())
    }

    @Test
    fun theCapturedMessageSurvivesTheWire() {
        server.messages[34] = Mail(captured, listOf("\\UNHEARD"), "27-Dec-2026 17:27:40 +0000")
        client().use {
            it.connectAndAuthenticate()
            it.selectInbox()
            val message = it.fetchMessage(34)
            assertEquals("27-Dec-2026 17:27:40 +0000", message.internalDate())
            assertEquals(22_790, message.voicemail().audioBytes().size)
        }
    }

    @Test
    fun aMailboxAtItsLimitOfTwentyFiveWithGapsInTheNumbers() {
        val uids = ((8L..21L) + (23L..29L) + (31L..34L)).toList()
        uids.forEach { server.messages[it] = Mail(captured, listOf("\\Flagged", "\\UNHEARD")) }
        client().use {
            it.connectAndAuthenticate()
            it.selectInbox()
            assertEquals(uids.toSet(), it.listFlags().keys)
        }
    }

    @Test
    fun aHeardMessageLosesUnheardAndTheUpperCaseSeenFlagCounts() {
        server.messages[34] = Mail(captured, listOf("\\Seen"))
        server.messages[33] = Mail(captured, listOf("\\SEEN", "\\UNHEARD"))
        client().use {
            it.connectAndAuthenticate()
            val flags = it.listFlags()
            assertTrue(isHeard(flags.getValue(34), serverUsesUnheardFlag = true))
            assertTrue(isHeard(flags.getValue(33), serverUsesUnheardFlag = true))
        }
    }

    @Test
    fun aFullLiveMailboxListingKeepsHeardAndUnheardApart() {
        // 24 messages in a 25 message mailbox, one of them heard, two recent (live line, 2026-12-27).
        for (uid in 1L..24L) {
            val flags = mutableListOf("\\Flagged", if (uid == 24L) "\\Seen" else "\\UNHEARD")
            if (uid <= 2L) flags += "\\Recent"
            server.messages[uid] = Mail(captured, flags)
        }
        client().use {
            it.connectAndAuthenticate()
            it.selectInbox()
            val listed = it.listFlags()
            assertEquals(24, listed.size)
            assertEquals(listOf(24L), listed.filterValues { flags -> isHeard(flags, true) }.keys.toList())
        }
    }
}
