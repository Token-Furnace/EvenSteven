package org.evensteven.phone.sms.eligibility

import java.io.File
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.sms.CARRIER_SEND_UNKNOWN
import org.evensteven.phone.sms.isUnconfirmedSend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #41: a text requested from outside the app is sent and stored, or visibly fails. */
class SmsEntrySendTest {

    private val sent = mutableListOf<Triple<Int, String, String>>()
    private val shown = mutableListOf<VoipMessageSendResult>()

    private fun run(
        to: String = "5550100",
        body: String = "on my way",
        sim: EntrySim = EntrySim.Use(3),
        send: () -> VoipMessageSendResult? = { VoipMessageSendResult.Dispatched("x", "t") },
    ) = sendFromEntry(
        to, body, { sim },
        { sub, address, text -> sent += Triple(sub, address, text); send() },
        { _, result -> shown += result },
    )

    @Test
    fun aGoodRequestIsSentOnTheResolvedSim() {
        assertEquals("dispatched", run())
        assertEquals(listOf(Triple(3, "5550100", "on my way")), sent)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun everyRefusalIsShownAndNothingIsSent() {
        assertEquals("no_subscription", run(sim = EntrySim.None("no_subscription")))
        assertEquals("role_lost", run(sim = EntrySim.None("role_lost")))
        assertEquals("invalid", run(body = " "))
        assertEquals("invalid", run(to = ""))
        assertEquals(4, shown.size)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun everyFailedSendIsShownAndAnUnknownOneIsNotCalledFailed() {
        run(send = { VoipMessageSendResult.Failed("carrier_send_partial_failure") })
        run(send = { null })
        assertEquals(2, shown.size)
        assertFalse(shown.any { it.isUnconfirmedSend() })
        run(send = { VoipMessageSendResult.Failed(CARRIER_SEND_UNKNOWN, mayHaveLeft = true) })
        run(send = { throw IllegalStateException() })
        assertTrue(shown.drop(2).size == 2 && shown.drop(2).all { it.isUnconfirmedSend() })
    }

    /** The Android entries themselves need a device; pin that both use the path above. */
    @Test
    fun bothEntriesUseTheStoredSendPath() {
        val path = "src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt"
        val source = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        assertTrue(source.contains("CarrierSmsHistoryHolder.send(context, sub, to, text)"))
        assertTrue(source.substringAfter("class RespondEligibilityService").contains("sendFromEntry(applicationContext, recipient, body, sim)"))
        assertTrue(source.substringAfter("class ComposeEligibilityActivity").contains("sendFromEntry(app, recipient, body)"))
        assertFalse("no second sender beside the stored path", source.contains("AndroidSmsSender("))
    }
}
