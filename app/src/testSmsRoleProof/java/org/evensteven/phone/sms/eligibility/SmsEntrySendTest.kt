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

    private val pictureSent = mutableListOf<Triple<Int, String, String>>()

    private fun runPicture(
        to: String = "5550100",
        body: String = "",
        picture: String? = "content://pic/1",
        sim: EntrySim = EntrySim.Use(3),
        send: () -> VoipMessageSendResult = { VoipMessageSendResult.Dispatched("x", "t") },
    ) = sendPictureFromEntry(
        to, body, picture, { sim },
        { sub, address, text, pic ->
            pictureSent += Triple(sub, address, text)
            assertEquals("content://pic/1", pic)
            send()
        },
        { _, result -> shown += result },
    )

    /** #1106: a picture alone, to one person, on the resolved SIM — exactly one call. */
    @Test
    fun aPictureWithoutWordsIsSentOnceToOnePerson() {
        assertEquals("dispatched", runPicture())
        assertEquals(listOf(Triple(3, "5550100", "")), pictureSent)
        assertTrue(shown.isEmpty())
    }

    /** #1106: a group picture is one call carrying every distinct person and the words together. */
    @Test
    fun aGroupPictureIsOneCallWithAllPeopleAndWordsTogether() {
        assertEquals("dispatched", runPicture(to = "6000000001;+1 600 000 0001,6000000002;6000000003", body = "look"))
        assertEquals(listOf(Triple(3, "6000000001;6000000002;6000000003", "look")), pictureSent)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun tenPeopleFitOneGroupPictureElevenDoNot() {
        val ten = (1..10).joinToString(";") { "600000000$it" }
        assertEquals("dispatched", runPicture(to = ten))
        assertEquals(1, pictureSent.size)
        val eleven = (1..11).joinToString(";") { "600000000$it" }
        assertEquals("invalid", runPicture(to = eleven))
        assertEquals(1, pictureSent.size)
        assertEquals(1, shown.size)
        assertTrue(shown.single() is VoipMessageSendResult.Failed)
    }

    @Test
    fun aMissingPictureOrPersonOrSimIsShownAndNothingIsSent() {
        assertEquals("invalid", runPicture(picture = null))
        assertEquals("invalid", runPicture(picture = " "))
        assertEquals("invalid", runPicture(to = ""))
        assertEquals("no_subscription", runPicture(sim = EntrySim.None("no_subscription")))
        assertEquals(4, shown.size)
        assertTrue(pictureSent.isEmpty())
    }

    @Test
    fun aRefusedOrUncertainPictureSendIsShownNeverSilent() {
        assertEquals("picture_not_sent", runPicture(send = { VoipMessageSendResult.Failed("picture_not_sent") }))
        assertEquals(CARRIER_SEND_UNKNOWN, runPicture(send = { throw IllegalStateException() }))
        assertEquals(2, shown.size)
        val refused = shown[0] as VoipMessageSendResult.Failed
        assertEquals("picture_not_sent", refused.reason)
        assertFalse(refused.mayHaveLeft)
        assertTrue((shown[1] as VoipMessageSendResult.Failed).mayHaveLeft)
    }

    /** The Android entries themselves need a device; pin that both use the path above. */
    @Test
    fun bothEntriesUseTheStoredSendPath() {
        val path = "src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt"
        val source = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        assertTrue(source.contains("CarrierSmsHistoryHolder.send(context, sub, to, text)"))
        assertTrue(source.substringAfter("class RespondEligibilityService").contains("sendFromEntry(applicationContext, recipient, body, sim)"))
        assertTrue(source.substringAfter("class ComposeEligibilityActivity").contains("sendFromEntry(app, recipient, body)"))
        assertTrue(source.substringAfter("class ComposeEligibilityActivity").contains("sendPictureFromEntry(app, recipient, body, attachedPicture)"))
        assertTrue(source.contains("CarrierSmsHistoryHolder.sendPicture(context, sub, to, Uri.parse(picture), text)"))
        assertFalse("no second sender beside the stored path", source.contains("AndroidSmsSender("))
    }
}
