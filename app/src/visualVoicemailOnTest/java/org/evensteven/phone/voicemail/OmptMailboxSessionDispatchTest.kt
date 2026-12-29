package org.evensteven.phone.voicemail

import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import kotlin.concurrent.thread
import org.evensteven.voicemail.omtp.DigestMd5Utils
import org.evensteven.voicemail.omtp.VvmImapClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Production dispatch through the OmptMailboxSession adapter against a stand-in mailbox server. */
class OmptMailboxSessionDispatchTest {

    private val commands = mutableListOf<String>()
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())

    init {
        thread(isDaemon = true) { runCatching { serve() } }
    }

    @After fun stop() = server.close()

    private fun client() = VvmImapClient(
        VvmImapClient.Config(
            "127.0.0.1", server.localPort, "user", "pass=word",
            VvmImapClient.TlsPolicy.STARTTLS_IF_OFFERED, null, 3_000, 3_000, "audio/amr", null,
        ),
    )

    private fun heard(uid: Long) = SavedVoicemail(
        uid = uid, caller = null, receivedAtMs = 0L, durationSeconds = 0, heard = false,
        heardNotSent = true, audioFile = null,
    )

    @Test fun readOnlyDispatchOpensExamineAndIssuesNoStore() {
        client().use { c ->
            c.connectAndAuthenticate()
            val session = OmptMailboxSession(c)
            assertEquals(4242L, session.openReadOnly())
        }
        assertTrue(commands.any { it == "EXAMINE INBOX" })
        assertEquals(false, commands.any { it == "SELECT INBOX" })
        assertEquals(false, commands.any { it.startsWith("UID STORE") })
    }

    @Test fun normalDispatchFlushesStagedHeardWriteAtTheCarrier() {
        client().use { c ->
            c.connectAndAuthenticate()
            val session = OmptMailboxSession(c)
            session.open()
            val flushed = mutableListOf<Long>()
            ProvisioningVerification(object : VerificationPersist {
                override fun pending(): Boolean = false
                override fun setPending(pending: Boolean) { }
            }).flushPendingHeard(session, listOf(heard(7L)), flushed::add)
            assertEquals(listOf(7L), flushed)
        }
        assertTrue(commands.any { it.startsWith("UID STORE 7") })
    }

    private fun serve(): Unit {
        server.accept().use { socket ->
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val output = socket.getOutputStream()
        fun say(vararg lines: String) {
            lines.forEach { output.write("$it\r\n".toByteArray(Charsets.ISO_8859_1)) }
            output.flush()
        }
        say("* OK stand-in ready.")
        while (true) {
            val line = input.readLine() ?: return
            val tag = line.substringBefore(' ')
            val command = line.substringAfter(' ')
            commands += command
            when {
                command == "CAPABILITY" -> say("* CAPABILITY IMAP4rev1", "$tag OK CAPABILITY completed")
                command == "AUTHENTICATE DIGEST-MD5" -> {
                    say("+ " + Base64.getEncoder().encodeToString("realm=\"\",nonce=\"abc\",algorithm=md5-sess,qop=\"auth\",charset=utf-8".toByteArray()))
                    val sent = DigestMd5Utils.parseDigestMessage(String(Base64.getDecoder().decode(input.readLine())))
                    val expected = DigestMd5Utils.Data(
                        "user", "pass=word", sent["realm"], "abc", sent["nc"], sent["cnonce"],
                        sent["digest-uri"], "auth", true,
                    )
                    say("+ " + Base64.getEncoder().encodeToString(("rspauth=" + DigestMd5Utils.computeResponse(expected, true)).toByteArray()))
                    input.readLine()
                    say("$tag OK LOGIN Ok.")
                }
                command == "SELECT INBOX" -> say("* 0 EXISTS", "* OK [UIDVALIDITY 42] Ok", "$tag OK [READ-WRITE] Ok")
                command == "EXAMINE INBOX" -> say("* 0 EXISTS", "* OK [UIDVALIDITY 4242] Ok", "$tag OK [READ-ONLY] Ok")
                command.startsWith("UID STORE 7 ") -> say("$tag OK STORE completed.")
                command == "LOGOUT" -> return say("* BYE", "$tag OK LOGOUT completed")
                else -> say("$tag BAD unexpected")
            }
        }
    }
}
}
