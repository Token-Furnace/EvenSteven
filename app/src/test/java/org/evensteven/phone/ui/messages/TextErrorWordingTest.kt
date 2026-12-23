package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.service.SipCallGuards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #864: a text that cannot be sent has its own message, never the call wording,
 * with the raw reason on the line beneath. The coordinator and the composables
 * have no host-JVM harness, so their use of the strings is pinned in source.
 */
class TextErrorWordingTest {

    private val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun source(path: String) = File(main, "java/org/evensteven/phone/$path").readText()

    private fun strings(dir: File): Map<String, String> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(dir, "strings.xml")).getElementsByTagName("string")
        return (0 until nodes.length).associate {
            nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent
        }
    }

    /** Message to the position of its raw-reason argument. */
    private val messages = mapOf(
        "msg_err_account_missing" to 1,
        "msg_err_account_disabled" to 2,
        "msg_err_account_offline" to 2,
        "msg_err_engine_unavailable" to 1,
        "msg_err_engine_refused" to 1,
        "msg_err_engine_no_texts" to 1,
        "msg_account_offline" to 2,
    )

    @Test
    fun rawLineIsTheStateAndTheDetailExactlyAsReported() {
        assertEquals("ERROR: 403 Forbidden", SipCallGuards.rawAccountState(RegistrationState.ERROR, "403 Forbidden"))
        assertEquals("UNREGISTERED", SipCallGuards.rawAccountState(RegistrationState.UNREGISTERED, ""))
        assertEquals("UNREGISTERED", SipCallGuards.rawAccountState(RegistrationState.UNREGISTERED, null))
    }

    @Test
    fun everyLocaleHasTheRawReasonOnItsOwnLastLine() {
        val dirs = File(main, "res").listFiles { f -> f.name.startsWith("values") && File(f, "strings.xml").isFile }!!
        assertTrue("found ${dirs.size} locales", dirs.size >= 19)
        for (dir in dirs) {
            val strings = strings(dir)
            for ((name, position) in messages) {
                val lines = strings.getValue(name).split("\\n")
                assertEquals("${dir.name}/$name", 2, lines.size)
                assertEquals("${dir.name}/$name", "%$position\$s", lines[1])
                assertFalse("${dir.name}/$name mentions SIM", lines[0].contains("SIM"))
            }
        }
    }

    @Test
    fun englishMessagesTalkAboutTextsNotCalls() {
        val strings = strings(File(main, "res/values"))
        for (name in messages.keys) {
            val text = strings.getValue(name)
            assertTrue("$name: $text", text.contains("Text"))
            assertFalse("$name: $text", Regex("\\bcalls?\\b", RegexOption.IGNORE_CASE).containsMatchIn(text))
        }
    }

    @Test
    fun textSendPathsUseNoCallWording() {
        val coordinator = source("service/UnifiedCallCoordinator.kt")
        val start = coordinator.indexOf("    fun sendSipMessage(")
        val end = coordinator.indexOf("    private fun sendThroughProvider(")
        assertTrue("send window not found", start in 0 until end)
        val send = coordinator.substring(start, end)
        assertFalse(send.contains("route_err_"))
        // Holds the engine-wide notice, which is worded for calls.
        assertFalse(send.contains("engineInitError"))
        assertTrue(send.contains("R.string.msg_err_engine_unavailable, engineInitReason"))

        assertFalse(source("ui/messages/MessagesTab.kt").contains("route_err_"))
    }

    /** #935: an engine without SIP MESSAGE says that, not that it refused. */
    @Test
    fun engineWithoutTextsSaysSo() {
        assertTrue(
            "if (eng.supportsMessages) R.string.msg_err_engine_refused else R.string.msg_err_engine_no_texts" in
                source("service/UnifiedCallCoordinator.kt")
        )
    }

    /** One line with an ellipsis would hide the raw reason of a failed text. */
    @Test
    fun failedBubbleShowsTheWholeError() {
        val details = source("ui/messages/MessagesConversation.kt").split("item.visibleErrorDetail?.let").drop(1)
        assertEquals(2, details.size)
        for (detail in details) assertFalse(detail.substringBefore("}").contains("maxLines"))
    }
}
