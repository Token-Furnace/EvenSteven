package org.evensteven.phone.ui.messages

import java.io.File
import org.evensteven.phone.messaging.VoipMsDirectPort
import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.components.fillSupportMessage
import org.evensteven.phone.ui.components.parseProviderIssues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The help sheet of a rejected message says what this message's provider said, and names a cause only when it is known. */
class MessageRefusalTest {

    private val issues = parseProviderIssues(
        listOf(File("src/main/assets/provider_issues.json"), File("app/src/main/assets/provider_issues.json"))
            .first { it.exists() }.readText()
    )

    private fun refusal(words: String, provider: String? = "voip.ms", picture: Boolean = false) = messageRefusal(
        MessageItemUi(
            stableKey = "k", id = "relay-out:1", accountId = "a", remoteAddress = "2265550199", body = "my private words",
            isOutgoing = true, status = MessageStatusKind.REJECTED, errorDetail = words, timestampMs = 0L
        ),
        provider, picture, "2265550100", issues
    )

    private fun MessageRefusal.support() = fillSupportMessage(issue, fill)

    @Test
    fun aSipRefusalShowsItsOwnWordsAndNoGuessedCause() {
        for (words in listOf("SIP 488", "Not Acceptable Here")) {
            val shown = refusal(words, provider = "Telnyx")!!
            assertEquals(listOf(words), shown.issue.exactWords)
            assertEquals("Telnyx", shown.issue.provider)
            assertEquals("", shown.issue.plainText)
            assertFalse(shown.issue.isLimitation)
            assertTrue(shown.support().contains("Exact error: $words\n"))
        }
    }

    @Test
    fun aRelayRefusalIsNotTheTokenRow() {
        val shown = refusal("limit_reached")!!
        assertEquals(listOf("limit_reached"), shown.issue.exactWords)
        assertEquals("message_refused", shown.issue.id)
        assertFalse(shown.support().contains("3CX"))
        assertEquals("message_refused", refusal("")!!.issue.id) // wordless, but not from the direct route
    }

    @Test
    fun aVoipMsSendingFailedEventIsTheTokenRow() {
        val shown = refusal("message.sending_failed", provider = "voip.ms")!!
        assertEquals("provider.voipms.token-route-switch-off", shown.issue.id)
        assertEquals("voip.ms", shown.issue.provider)
    }

    @Test
    fun aNonVoipSendingFailedEventKeepsGenericProviderRefusal() {
        val shown = refusal("message.sending_failed", provider = "Telnyx")!!
        assertEquals("message_refused", shown.issue.id)
        assertEquals("Telnyx", shown.issue.provider)
        assertEquals(listOf("message.sending_failed"), shown.issue.exactWords)
    }

    @Test
    fun aWordlessDirectRefusalIsTheTokenRow() {
        val shown = refusal(VoipMsDirectPort.REFUSED_NO_REASON, provider = null)!!
        assertEquals("provider.voipms.token-route-switch-off", shown.issue.id)
        assertEquals(emptyList<String>(), shown.issue.exactWords) // our sentence is not voip.ms' words
        assertTrue(shown.support().contains("voip.ms answered: no reason given"))
        assertEquals("provider.voipms.token-route-switch-off", refusal("message.sending_failed")!!.issue.id)
    }

    @Test
    fun anAuthRefusalIsNotTheTokenRow() {
        val shown = refusal(VoipMsDirectPort.REFUSED_AUTH, provider = null)!!
        assertEquals("message_refused", shown.issue.id)
        assertEquals(emptyList<String>(), shown.issue.exactWords)
        assertEquals("voip.ms", shown.issue.provider)
        assertFalse(shown.issue.plainText.contains("3CX")) // not the route-switch case
        assertTrue(shown.issue.plainText.contains("401/403"))
        assertTrue(shown.support().contains("HTTP 401/403"))
    }

    @Test
    fun anUnknownProviderGetsNoName() {
        val shown = refusal("Forbidden", provider = null)!!
        assertEquals("", shown.issue.provider)
        assertTrue(shown.support().startsWith("I sent a text message from my provider account."))
    }

    @Test
    fun ourOwnCheckHasNoProviderSheet() {
        val port = VoipMsDirectPort(org.evensteven.phone.messaging.VoipMsDirectConfig("", ""))
        val answer = port.send(org.evensteven.phone.messaging.ProviderOutgoing("relay-out:1", "2265550199", "x", emptyList()))
        assertNull(refusal((answer as org.evensteven.phone.messaging.ProviderSendOutcome.Answered).reason))
    }

    @Test
    fun theSupportMessageNeverHoldsTheTextOrAGap() {
        for (words in listOf("limit_reached", "", VoipMsDirectPort.REFUSED_NO_REASON)) for (picture in listOf(true, false)) {
            val text = refusal(words, picture = picture)!!.support()
            assertFalse(text, text.contains("my private words") || text.contains("token", ignoreCase = true) || text.contains('{'))
            assertTrue(text, text.contains(if (picture) "a picture message" else "a text message"))
        }
    }

    @Test
    fun theProviderNameComesFromTheLine() {
        fun account(preset: ProviderPreset, domain: String) =
            SipAccount(id = "a", displayName = "Line", preset = preset, username = "u", password = "", domain = domain)
        assertEquals("voip.ms", refusalProviderName(account(ProviderPreset.CUSTOM, "toronto.voip.ms")))
        assertEquals("Telnyx", refusalProviderName(account(ProviderPreset.TELNYX, "sip.telnyx.com")))
        assertNull(refusalProviderName(account(ProviderPreset.CUSTOM, "sip.example.org")))
        assertNull(refusalProviderName(null))
    }
}
