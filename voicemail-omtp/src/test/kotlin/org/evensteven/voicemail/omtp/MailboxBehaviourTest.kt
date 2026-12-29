package org.evensteven.voicemail.omtp

import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import org.evensteven.voicemail.omtp.VvmImapExceptions.AuthenticationException
import org.evensteven.voicemail.omtp.VvmImapExceptions.CommandNotAllowedException
import org.evensteven.voicemail.omtp.VvmImapExceptions.ImapException
import org.evensteven.voicemail.omtp.VvmImapExceptions.ProtocolException
import org.evensteven.voicemail.omtp.VvmImapExceptions.TlsRequiredException
import org.evensteven.voicemail.testkit.ScriptedMailbox
import org.evensteven.voicemail.testkit.ScriptedMailbox.Companion.voiceMail
import org.evensteven.voicemail.testkit.ScriptedMailbox.Mail
import org.evensteven.voicemail.testkit.ScriptedMailbox.Reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The mailbox client against servers that answer well and badly. */
class MailboxBehaviourTest {
    private val server = ScriptedMailbox()
    private val log = mutableListOf<String>()

    @After fun stop() = server.close()

    private fun client(
        password: String = "secret",
        policy: VvmImapClient.TlsPolicy = VvmImapClient.TlsPolicy.STARTTLS_IF_OFFERED,
    ) = VvmImapClient(
        VvmImapClient.Config(
            "127.0.0.1", server.port, "user", password, policy, null, 2_000, 700, null, log::add,
        ),
    )

    private fun <T> session(block: (VvmImapClient) -> T): T = client().use {
        it.connectAndAuthenticate()
        block(it)
    }

    private fun on(command: String, vararg lines: String, close: Boolean = false) {
        server.script = { if (it.startsWith(command)) Reply(lines.toList(), close) else null }
    }

    @Test
    fun theStrictPolicyStopsBeforeAnyLogin() {
        assertThrows(TlsRequiredException::class.java) {
            client(policy = VvmImapClient.TlsPolicy.REQUIRE_TLS).use { it.connectAndAuthenticate() }
        }
        assertEquals(emptyList<String>(), server.sent("AUTHENTICATE"))
        assertEquals(emptyList<String>(), server.sent("LOGIN"))
    }

    @Test
    fun aServerWithOnlyOtherLoginMethodsIsRefusedWithoutSendingAnything() {
        for (capability in listOf("IMAP4rev1 AUTH=PLAIN", "IMAP4rev1 LOGINDISABLED")) {
            server.capability = capability
            server.commands.clear()
            assertThrows(AuthenticationException::class.java) { session {} }
            assertEquals(emptyList<String>(), server.sent("AUTHENTICATE") + server.sent("LOGIN "))
        }
    }

    @Test
    fun aWrongPasswordIsAnAuthenticationError() {
        assertThrows(AuthenticationException::class.java) { client(password = "wrong").use { it.connectAndAuthenticate() } }
    }

    @Test
    fun aServerThatCannotProveItKnowsThePasswordIsRejected() {
        on("AUTHENTICATE", "+ " + "cmVhbG09IiIsbm9uY2U9ImFiYyIsYWxnb3JpdGhtPW1kNS1zZXNzLHFvcD0iYXV0aCI=")
        server.script = { command ->
            when {
                command.startsWith("AUTHENTICATE") ->
                    Reply(listOf("+ cmVhbG09IiIsbm9uY2U9ImFiYyIsYWxnb3JpdGhtPW1kNS1zZXNzLHFvcD0iYXV0aCI="))
                // The client's answer arrives as its own line.
                command.length > 40 && ' ' !in command -> Reply(listOf("+ cnNwYXV0aD0wMDAw"))
                else -> null
            }
        }
        assertThrows(ImapException::class.java) { client().use { it.connectAndAuthenticate() } }
    }

    @Test
    fun passwordsAndSaslDataStayOutOfTheLog() {
        session { it.selectInbox() }
        val text = log.joinToString("\n")
        assertFalse(text, "secret" in text)
        assertFalse(text, "cmVhbG09" in text)
    }

    @Test
    fun aBadGreetingIsAProtocolError() {
        server.greeting = "HTTP/1.1 400 Bad Request"
        assertThrows(ProtocolException::class.java) { session {} }
    }

    @Test
    fun aSilentServerTimesOut() {
        on("SELECT")
        assertThrows(SocketTimeoutException::class.java) { session { it.selectInbox() } }
    }

    @Test
    fun aClosedConnectionIsAnEndOfFile() {
        on("SELECT", "* BYE going away", close = true)
        assertThrows(EOFException::class.java) { session { it.selectInbox() } }
    }

    @Test
    fun aLiteralCutShortIsAnEndOfFile() {
        on("UID FETCH 5", "* 1 FETCH (UID 5 BODY[] {5000}", "only this", close = true)
        assertThrows(EOFException::class.java) { session { it.fetchMessage(5) } }
    }

    @Test
    fun anAbsurdLiteralSizeIsRefusedBeforeItIsRead() {
        on("UID FETCH 5", "* 1 FETCH (UID 5 BODY[] {2000000000}", "{tag} OK", close = true)
        val error = assertThrows(IOException::class.java) { session { it.fetchMessage(5) } }
        assertTrue(error.message, "too large" in error.message.orEmpty())
    }

    @Test
    fun aMessageThatIsGoneIsAProtocolError() {
        assertThrows(ProtocolException::class.java) { session { it.fetchMessage(404) } }
    }

    @Test
    fun aRefusedCommandCarriesNoSuccess() {
        for (command in listOf("SELECT", "EXAMINE", "UID FETCH 1:*", "UID STORE", "UID EXPUNGE")) {
            server.messages[1] = Mail(voiceMail())
            on(command, "{tag} NO not today")
            assertThrows(command, ImapException::class.java) {
                session {
                    when (command) {
                        "SELECT" -> it.selectInbox()
                        "EXAMINE" -> it.examineInbox()
                        "UID FETCH 1:*" -> it.listFlags()
                        "UID STORE" -> it.markSeen(1)
                        else -> {
                            it.selectInbox()
                            it.deleteAndExpunge(1)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun uidValidityIsReadFromBothWaysOfOpening() {
        server.uidValidity = 4_294_967_295
        assertEquals(4_294_967_295, session { it.selectInbox() })
        assertEquals(4_294_967_295, session { it.examineInbox() })
        // One TELUS server goes past the 32 bits of RFC 3501.
        server.uidValidity = 16_518_535_333
        assertEquals(16_518_535_333, session { it.selectInbox() })
        assertEquals(16_518_535_333, session { it.examineInbox() })
        server.uidValidity = null
        assertEquals(VvmImapClient.UID_VALIDITY_UNKNOWN, session { it.selectInbox() })
        assertEquals(VvmImapClient.UID_VALIDITY_UNKNOWN, session { it.examineInbox() })
    }

    @Test
    fun examineSendsExamineAndNeverSelect() {
        session { it.examineInbox() }
        assertEquals(1, server.sent("EXAMINE INBOX").size)
        assertEquals(0, server.sent("SELECT").size)
    }

    @Test
    fun anEmptyMailboxListsNothing() {
        assertEquals(emptyMap<Long, Set<String>>(), session { it.selectInbox(); it.listFlags() })
    }

    @Test
    fun deletedMessagesAreNotListed() {
        server.messages[1] = Mail(voiceMail(), listOf("\\Deleted"))
        server.messages[2] = Mail(voiceMail(), listOf("\\Seen"))
        assertEquals(setOf(2L), session { it.listFlags().keys })
    }

    @Test
    fun onlyThePermittedFlagsCanBeStored() {
        server.messages[1] = Mail(voiceMail())
        session {
            for (flag in listOf("\\Answered", "\\Flagged", "\\Draft", "\\Seen) (\\Deleted", "")) {
                assertThrows(flag, CommandNotAllowedException::class.java) { it.setFlag(1, flag) }
            }
        }
        assertEquals(emptyList<String>(), server.sent("UID STORE"))
    }

    @Test
    fun deletingLeavesMessagesAnotherClientMarkedWhenTheServerHasUidPlus() {
        server.messages[1] = Mail(voiceMail())
        server.messages[2] = Mail(voiceMail(), listOf("\\Deleted"))
        session { it.selectInbox(); it.deleteAndExpunge(1) }
        assertEquals(listOf(2L), server.messages.keys.toList())
    }

    @Test
    fun withoutUidPlusThePlainExpungeIsUsed() {
        server.capability = "IMAP4rev1"
        server.messages[1] = Mail(voiceMail())
        session { it.selectInbox(); it.deleteAndExpunge(1) }
        assertEquals(listOf("EXPUNGE"), server.sent("EXPUNGE"))
    }

    @Test
    fun fetchingAsksForTheBodyWithoutMarkingItRead() {
        server.messages[3] = Mail(voiceMail(), listOf("\\UNHEARD"), " 7-Dec-2026 13:15:50 -0400")
        val message = session { it.fetchMessage(3) }
        assertEquals(" 7-Dec-2026 13:15:50 -0400", message.internalDate())
        assertEquals(setOf("\\UNHEARD"), message.flags())
        assertTrue(server.sent("UID FETCH 3").single().contains("BODY.PEEK[]"))
        assertEquals(listOf("\\UNHEARD"), server.messages.getValue(3).flags.toList())
    }

    @Test
    fun closingSaysLogoutAndASecondCloseDoesNothing() {
        val mailbox = client()
        mailbox.connectAndAuthenticate()
        mailbox.close()
        mailbox.close()
        assertEquals(1, server.sent("LOGOUT").size)
    }

    @Test
    fun closingAfterABrokenConnectionDoesNotThrow() {
        on("SELECT", "* BYE", close = true)
        val mailbox = client()
        mailbox.connectAndAuthenticate()
        runCatching { mailbox.selectInbox() }
        mailbox.close()
    }
}
