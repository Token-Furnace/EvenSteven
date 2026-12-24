package org.evensteven.phone.service

import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regression tests for [JoinNotificationPolicy.notificationBody]: the receive
 * notification policy over stored rows (counter-join #747). Pure policy only;
 * fixtures construct [VoipMessage] directly, no Android framework.
 */
class JoinNotificationPolicyTest {

    private fun msg(
        id: String,
        body: String,
        timestampMs: Long,
        direction: VoipMessageDirection = VoipMessageDirection.INCOMING,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        sender: String = "alice@pbx.local",
        line: String = "acc-1",
        isRead: Boolean = false,
        status: VoipMessageStatus = VoipMessageStatus.RECEIVED,
    ) = VoipMessage(
        id = id,
        threadKey = "acc-1|alice@pbx.local",
        accountId = line,
        remoteAddress = sender,
        remoteDisplayName = "Alice",
        body = body,
        direction = direction,
        status = status,
        transport = transport,
        timestampMs = timestampMs,
        isRead = isRead,
        errorDetail = "",
    )

    private fun piece(id: String, payload: String, n: Int, m: Int, timestampMs: Long): VoipMessage =
        msg(id = id, body = payload + " ($n/$m)", timestampMs = timestampMs)

    // --------------------------------------------------- completing arrival

    @Test
    fun completingArrivalShowsJoinedSetText() {
        val saved = piece("p3", " gamma", 3, 3, 3000L)
        val threadRows = listOf(
            piece("p1", "Alpha", 1, 3, 1000L),
            piece("p2", " beta", 2, 3, 2000L),
        )
        assertEquals("Alpha beta gamma", JoinNotificationPolicy.notificationBody(saved, threadRows))
    }

    @Test
    fun completingArrivalKeepsJoinedTextWhenSavedAlreadyAmongThreadRows() {
        val saved = piece("p2", " beta", 2, 2, 2000L)
        val threadRows = listOf(
            piece("p1", "Alpha", 1, 2, 1000L),
            saved,
        )
        assertEquals("Alpha beta", JoinNotificationPolicy.notificationBody(saved, threadRows))
    }

    // --------------------------------------------------- partial arrival

    @Test
    fun partialArrivalShowsPieceBodyWithCounter() {
        val saved = msg("s1", "one (1/2)", 1000L)
        assertEquals("one (1/2)", JoinNotificationPolicy.notificationBody(saved, emptyList()))
        assertEquals("one (1/2)", JoinNotificationPolicy.notificationBody(saved, listOf(msg("x", "unrelated", 500L))))
    }

    @Test
    fun partialArrivalKeepsPieceBodyEvenWhenOtherSetCompleted() {
        val saved = msg("z", "other (1/2)", 3000L)
        val threadRows = listOf(
            piece("a1", "A", 1, 2, 1000L),
            piece("a2", " B", 2, 2, 2000L),
        )
        assertEquals("other (1/2)", JoinNotificationPolicy.notificationBody(saved, threadRows))
    }

    // --------------------------------------------------- provider transport / outgoing

    @Test
    fun voipSmsGatewaySavedKeepsUnchangedBody() {
        val saved = msg("g", "gw piece (1/2)", 1000L, transport = VoipMessageTransport.VOIP_SMS_GATEWAY)
        val threadRows = listOf(
            piece("s1", "sip one", 1, 2, 1000L),
            piece("s2", " sip two", 2, 2, 2000L),
        )
        assertEquals("gw piece (1/2)", JoinNotificationPolicy.notificationBody(saved, threadRows))
    }

    @Test
    fun outgoingSavedKeepsUnchangedBody() {
        val saved = msg(
            "o1", "out piece (1/2)", 1000L,
            direction = VoipMessageDirection.OUTGOING, status = VoipMessageStatus.SENT,
        )
        val threadRows = listOf(
            piece("s1", "sip one", 1, 2, 1000L),
            piece("s2", " sip two", 2, 2, 2000L),
        )
        assertEquals("out piece (1/2)", JoinNotificationPolicy.notificationBody(saved, threadRows))
    }

    // --------------------------------------------------- purity / thread-open irrelevant

    @Test
    fun policyIsPureAndIgnoresThreadReadState() {
        val saved = piece("p3", " gamma", 3, 3, 3000L)
        val threadRows = listOf(
            piece("p1", "Alpha", 1, 3, 1000L),
            piece("p2", " beta", 2, 3, 2000L),
        )
        val read = saved.copy(isRead = true)
        assertEquals(
            "repeated calls must agree",
            JoinNotificationPolicy.notificationBody(saved, threadRows),
            JoinNotificationPolicy.notificationBody(saved, threadRows),
        )
        assertEquals("Alpha beta gamma", JoinNotificationPolicy.notificationBody(read, threadRows))
        assertEquals(
            "read state must not matter",
            JoinNotificationPolicy.notificationBody(saved, threadRows),
            JoinNotificationPolicy.notificationBody(read, threadRows),
        )
    }

    // --------------------------------------------------- hand-typed set

    @Test
    fun handTypedFullSetInOrderWithinWindowJoins() {
        val saved = msg("h2", " para two (2/2)", 2000L)
        val threadRows = listOf(msg("h1", "para one (1/2)", 1000L))
        assertEquals("para one para two", JoinNotificationPolicy.notificationBody(saved, threadRows))
    }

    @Test
    fun handTypedIncompleteSetStaysPieceBody() {
        val saved = msg("h1", "para one (1/2)", 1000L)
        val threadRows = emptyList<VoipMessage>()
        assertEquals("para one (1/2)", JoinNotificationPolicy.notificationBody(saved, threadRows))
    }
}
