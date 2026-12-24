package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1114: the Linphone engine used to drop every incoming SIP MESSAGE whose
 * text was blank (`if (text.isBlank()) return`) with no log line and no row.
 * It now classifies the arrival: typing/delivery chatter is suppressed with
 * one category log line, and a text-less user message is forwarded with an
 * empty body so the coordinator stores a visible placeholder row.
 *
 * A liblinphone Core cannot be constructed in a host JVM unit test, so this
 * pins the wiring text (repo precedent: [LinphoneMessageFromNameTest]); the
 * classification itself is proven by SipIncomingMessagePolicyTest in sip-api
 * and the on-phone lab send is the remaining device proof.
 */
class LinphoneIncomingPlaceholderTest {

    private val source: String =
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").also {
            assertTrue("LinphoneEngine.kt not found at ${it.absolutePath}", it.exists())
        }.readText()

    private fun handleIncomingWindow(): String {
        val start = source.indexOf("private fun handleIncomingSipMessage(")
        assertTrue("missing handleIncomingSipMessage declaration", start >= 0)
        val end = source.indexOf("listener.onSipMessageReceived(", start)
        assertTrue("missing onSipMessageReceived forward", end > start)
        return source.substring(start, end)
    }

    @Test
    fun blankTextNoLongerReturnsSilently() {
        assertFalse(
            "a blank incoming SIP message must not be dropped by an early return",
            handleIncomingWindow().contains("if (text.isBlank()) return"),
        )
    }

    @Test
    fun textIsReadFromPlainTextPartsOnly() {
        // Harden handling of non-text messages.
        val window = handleIncomingWindow()
        assertFalse(window.contains("message.utf8Text"))
        assertFalse(window.contains("message.textContent"))
        assertTrue(window.contains("part.utf8Text"))
    }

    @Test
    fun pictureAndFileTypesAreAcceptedByTheLibrary() {
        assertTrue(source.contains("ACCEPTED_CONTENT_TYPES.forEach(core::addContentTypeSupport)"))
    }

    @Test
    fun arrivalIsClassifiedByContentType() {
        val window = handleIncomingWindow()
        assertTrue(window.contains("SipIncomingMessagePolicy.classify(text, contentType, partTypes)"))
        assertTrue(window.contains("message.contentType"))
        assertTrue(window.contains("message.contents"))
    }

    @Test
    fun chatterIsSuppressedWithOneLogLineAndNoForward() {
        val window = handleIncomingWindow()
        assertTrue(window.contains("SipIncomingMessagePolicy.Kind.NOT_FOR_USER"))
        assertTrue(window.contains("suppressed"))
        assertTrue(window.contains("SipIncomingMessagePolicy.describe(contentType, partTypes, partSizes)"))
    }

    @Test
    fun placeholderArrivalIsLoggedWithoutContent() {
        val window = handleIncomingWindow()
        assertTrue(window.contains("SipIncomingMessagePolicy.Kind.UNSUPPORTED_PLACEHOLDER"))
        assertTrue(window.contains("SIP MESSAGE without text"))
    }
}
