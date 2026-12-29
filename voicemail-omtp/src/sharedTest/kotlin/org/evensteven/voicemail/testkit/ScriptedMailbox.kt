package org.evensteven.voicemail.testkit

import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.evensteven.voicemail.omtp.DigestMd5Utils

/**
 * A small mailbox server on the loopback address, plain IMAP with DIGEST-MD5 like the one Telus
 * runs, whose answers a test can change. All data is made up.
 */
class ScriptedMailbox(
    val user: String = "user",
    val password: String = "secret",
) : AutoCloseable {
    class Mail(
        val body: ByteArray?,
        flags: Collection<String> = emptyList(),
        val date: String = "27-Dec-2026 17:24:34 +0000",
    ) {
        val flags = CopyOnWriteArrayList(flags)
    }

    /** Raw answer to one command: lines to send, or nothing to say and close. */
    class Reply(val lines: List<String>, val close: Boolean = false)

    val messages = java.util.Collections.synchronizedMap(java.util.TreeMap<Long, Mail>())
    @Volatile var uidValidity: Long? = 1_700_000_001L
    @Volatile var capability = "IMAP4rev1 UIDPLUS"
    @Volatile var greeting = "* OK ready"
    @Volatile var realm = ""

    /** Return a [Reply] to replace the normal answer; `{tag}` in a line is the command's tag. */
    @Volatile var script: (command: String) -> Reply? = { null }

    val commands = CopyOnWriteArrayList<String>()
    val connections = AtomicInteger()
    private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                sockets += socket
                thread(isDaemon = true) { runCatching { socket.use(::serve) } }
            }
        }
    }

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
    }

    fun sent(prefix: String): List<String> = commands.filter { it.startsWith(prefix) }

    private fun serve(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        fun readLine(): String? {
            val line = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return null
                if (b == '\n'.code) return line.toString().removeSuffix("\r")
                line.append(b.toChar())
            }
        }
        var readOnly = false
        out.say(greeting)
        while (true) {
            val line = readLine() ?: return
            val tag = line.substringBefore(' ')
            val command = line.substringAfter(' ')
            commands += command
            val scripted = script(command)
            if (scripted != null) {
                scripted.lines.forEach { out.say(it.replace("{tag}", tag)) }
                if (scripted.close) return
                continue
            }
            val ok = "$tag OK done"
            when {
                command == "CAPABILITY" -> {
                    out.say("* CAPABILITY $capability")
                    out.say(ok)
                }
                command == "AUTHENTICATE DIGEST-MD5" -> {
                    out.say("+ " + encode("realm=\"$realm\",nonce=\"abc\",algorithm=md5-sess,qop=\"auth\",charset=utf-8"))
                    val sent = DigestMd5Utils.parseDigestMessage(
                        String(Base64.getDecoder().decode(readLine() ?: return)),
                    )
                    val expected = DigestMd5Utils.Data(
                        user, password, sent["realm"], "abc", sent["nc"], sent["cnonce"],
                        sent["digest-uri"], "auth", true,
                    )
                    if (sent["username"] != user ||
                        DigestMd5Utils.computeResponse(expected, false) != sent["response"]
                    ) {
                        out.say("$tag NO Login failed.")
                    } else {
                        out.say("+ " + encode("rspauth=" + DigestMd5Utils.computeResponse(expected, true)))
                        readLine() ?: return
                        out.say(ok)
                    }
                }
                command == "SELECT INBOX" || command == "EXAMINE INBOX" -> {
                    readOnly = command.startsWith("EXAMINE")
                    out.say("* ${messages.size} EXISTS")
                    uidValidity?.let { out.say("* OK [UIDVALIDITY $it] Ok") }
                    out.say(ok)
                }
                command == "UID FETCH 1:* (UID FLAGS)" -> {
                    messages.entries.toList().forEachIndexed { i, (uid, mail) ->
                        out.say("* ${i + 1} FETCH (UID $uid FLAGS (${mail.flags.joinToString(" ")}))")
                    }
                    out.say(ok)
                }
                command == "UID FETCH 1:* (UID INTERNALDATE BODY.PEEK[HEADER.FIELDS (MESSAGE-ID)])" -> {
                    messages.entries.toList().forEachIndexed { i, (uid, mail) ->
                        val id = mail.body?.toString(Charsets.ISO_8859_1)?.lineSequence()?.firstOrNull { it.startsWith("Message-ID:") }
                        val header = if (id == null) "\r\n" else "$id\r\n\r\n"
                        out.say("* ${i + 1} FETCH (UID $uid INTERNALDATE \"${mail.date}\" BODY[HEADER.FIELDS (\"MESSAGE-ID\")] {${header.length}}")
                        out.write(header.toByteArray(Charsets.ISO_8859_1))
                        out.say(")")
                    }
                    out.say(ok)
                }
                command == "UID SEARCH ALL" -> {
                    out.say("* SEARCH ${messages.keys.toList().joinToString(" ")}")
                    out.say(ok)
                }
                command.startsWith("UID FETCH ") -> {
                    val uid = command.split(' ')[2].toLong()
                    val mail = messages[uid]
                    if (mail?.body != null) {
                        out.say(
                            "* 1 FETCH (UID $uid INTERNALDATE \"${mail.date}\" " +
                                "FLAGS (${mail.flags.joinToString(" ")}) BODY[] {${mail.body.size}}",
                        )
                        out.write(mail.body)
                        out.say(")")
                    }
                    out.say(ok)
                }
                command.startsWith("UID STORE ") -> {
                    if (readOnly) {
                        out.say("$tag NO read-only mailbox")
                    } else {
                        val uid = command.split(' ')[2].toLong()
                        messages[uid]?.flags?.add(command.substringAfter('(').substringBefore(')'))
                        out.say(ok)
                    }
                }
                command == "EXPUNGE" || command.startsWith("UID EXPUNGE ") -> {
                    val only = command.removePrefix("UID EXPUNGE ").toLongOrNull()
                    synchronized(messages) {
                        messages.entries.removeAll { (uid, mail) ->
                            "\\Deleted" in mail.flags && (only == null || only == uid)
                        }
                    }
                    out.say(ok)
                }
                command == "LOGOUT" -> {
                    out.say("* BYE")
                    out.say(ok)
                    return
                }
                else -> out.say("$tag BAD unexpected")
            }
        }
    }

    private fun OutputStream.say(line: String) {
        write("$line\r\n".toByteArray(Charsets.ISO_8859_1))
        flush()
    }

    private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    companion object {
        val AMR: ByteArray = "#!AMR\n0123456789".toByteArray(Charsets.ISO_8859_1)

        /** A voice message as the carrier's mailbox stores it. */
        fun voiceMail(
            from: String = "5555550123@vvm.example.net",
            seconds: String = "7",
            type: String = "audio/amr",
            audio: ByteArray = AMR,
            messageId: String? = null,
        ): ByteArray = (
            (if (messageId == null) "" else "Message-ID: $messageId\r\n") +
                "From: <$from>\r\nContent-Duration: $seconds\r\n" +
                "Content-Type: multipart/mixed; boundary=\"b\"\r\n\r\n--b\r\nContent-Type: text/plain\r\n\r\nhello\r\n" +
                "--b\r\nContent-Type: $type\r\nContent-Transfer-Encoding: base64\r\n\r\n" +
                Base64.getEncoder().encodeToString(audio) + "\r\n--b--\r\n"
            ).toByteArray(Charsets.ISO_8859_1)
    }
}
