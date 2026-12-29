package org.evensteven.voicemail.omtp

import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mailbox server Telus runs (Courier-IMAP), as observed: no TLS, DIGEST-MD5 accepted but not
 * listed, an empty realm, its own flags, and stray untagged `NO` lines. All data here is made up.
 */
class TelusStyleMailboxTest {
    private val commands = CopyOnWriteArrayList<String>()
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val amr = "#!AMR\n12345".toByteArray(Charsets.ISO_8859_1)
    private var uid7Flags = "\\UNHEARD \\Flagged"

    init {
        thread(isDaemon = true) { runCatching { serve() } }
    }

    @After
    fun stop() = server.close()

    private fun client() = VvmImapClient(
        VvmImapClient.Config(
            "127.0.0.1", server.localPort, "user", "pass=word",
            VvmImapClient.TlsPolicy.STARTTLS_IF_OFFERED, null, 3_000, 3_000, null, null,
        ),
    )

    @Test
    fun readsMarksAndDeletes() {
        client().use { mailbox ->
            mailbox.connectAndAuthenticate()
            assertFalse(mailbox.isTlsActive)
            assertEquals(1_700_000_001L, mailbox.selectInbox())

            val flags = mailbox.listFlags()
            assertEquals("a deleted message is left out", setOf(7L, 9L), flags.keys)
            assertFalse(isHeard(flags.getValue(7), serverUsesUnheardFlag = true))
            assertTrue(isHeard(flags.getValue(9), serverUsesUnheardFlag = true))

            val message = mailbox.fetchMessage(7)
            assertEquals("audio/amr", message.voicemail.audioMimeType)
            assertArrayEquals(amr, message.voicemail.audioBytes)
            assertTrue("flags sent after the audio are read", VvmImapClient.hasFlag(message.flags, "\\UNHEARD"))

            mailbox.markSeen(7)
            assertTrue(isHeard(mailbox.listFlags().getValue(7), serverUsesUnheardFlag = true))
            mailbox.deleteAndExpunge(7)
        }
        assertTrue("only the chosen message is removed", "UID EXPUNGE 7" in commands)
        assertFalse(commands.any { it.startsWith("LOGIN") })
    }

    private fun serve(): Unit = server.accept().use { socket ->
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val output = socket.getOutputStream()
        fun say(vararg lines: String) {
            lines.forEach { output.write("$it\r\n".toByteArray(Charsets.ISO_8859_1)) }
            output.flush()
        }
        val capability = "IMAP4rev1 UIDPLUS CHILDREN NAMESPACE SORT QUOTA IDLE"
        say("* OK [CAPABILITY $capability] Courier-IMAP ready.")
        while (true) {
            val line = input.readLine() ?: return
            val tag = line.substringBefore(' ')
            val command = line.substringAfter(' ')
            commands += command
            when {
                command == "CAPABILITY" -> say("* CAPABILITY $capability", "$tag OK CAPABILITY completed")
                command == "AUTHENTICATE DIGEST-MD5" -> {
                    say("+ " + encode("realm=\"\",nonce=\"abc\",algorithm=md5-sess,qop=\"auth\",charset=utf-8"))
                    val sent = DigestMd5Utils.parseDigestMessage(String(Base64.getDecoder().decode(input.readLine())))
                    val expected = DigestMd5Utils.Data(
                        "user", "pass=word", sent["realm"], "abc", sent["nc"], sent["cnonce"],
                        sent["digest-uri"], "auth", true,
                    )
                    assertEquals(DigestMd5Utils.computeResponse(expected, false), sent["response"])
                    say("+ " + encode("rspauth=" + DigestMd5Utils.computeResponse(expected, true)))
                    input.readLine()
                    say("$tag OK LOGIN Ok.")
                }
                command == "SELECT INBOX" -> say(
                    "* 3 EXISTS", "* OK [UIDVALIDITY 1700000001] Ok", "* NO Error in IMAP command",
                    "$tag OK [READ-WRITE] Ok",
                )
                command == "UID FETCH 1:* (UID FLAGS)" -> say(
                    "* 1 FETCH (UID 7 FLAGS ($uid7Flags))",
                    "* 2 FETCH (FLAGS (\\Seen) UID 9)",
                    "* 3 FETCH (UID 12 FLAGS (\\deleted))",
                    "$tag OK FETCH completed.",
                )
                command.startsWith("UID FETCH 7 ") -> {
                    val mail = "From: <5555550123@vvm.example.net>\r\nContent-Duration: 3\r\n" +
                        "Content-Type: multipart/mixed; boundary=\"b\"\r\n\r\n--b\r\nContent-Type: audio/amr\r\n" +
                        "Content-Transfer-Encoding: base64\r\n\r\n" + Base64.getEncoder().encodeToString(amr) +
                        "\r\n--b--\r\n"
                    say(
                        "* 1 FETCH (UID 7 INTERNALDATE \"27-Dec-2026 17:24:34 +0000\" BODY[] {${mail.length}}",
                        "$mail FLAGS ($uid7Flags))",
                        "$tag OK FETCH completed.",
                    )
                }
                command == "UID STORE 7 +FLAGS (\\Seen)" -> {
                    uid7Flags = "\\Seen \\Flagged"
                    say("$tag OK STORE completed.")
                }
                command.startsWith("UID STORE 7 ") || command == "UID EXPUNGE 7" -> say("$tag OK completed.")
                command == "LOGOUT" -> return say("* BYE", "$tag OK LOGOUT completed")
                else -> say("$tag BAD unexpected")
            }
        }
    }

    private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
}
