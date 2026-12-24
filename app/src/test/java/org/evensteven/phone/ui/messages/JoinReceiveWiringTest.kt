package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Receive-path wiring regression tests for counter-join #747: stored rows ->
 * [List<VoipMessage>.toJoinPresentedItems] bubbles (MessagesMapping.kt).
 *
 * Fixtures construct [VoipMessage] directly, exactly like MessagesRegressionTest;
 * everything under test is pure mapping over stored rows, no Android framework.
 */
class JoinReceiveWiringTest {

    // ---------------------------------------------------------------- fixtures

    private fun msg(
        id: String,
        body: String,
        timestampMs: Long,
        direction: VoipMessageDirection = VoipMessageDirection.INCOMING,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        sender: String = "alice@pbx.local",
        line: String = "acc-1",
        threadKey: String = "acc-1|alice@pbx.local",
        status: VoipMessageStatus = VoipMessageStatus.RECEIVED,
    ) = VoipMessage(
        id = id,
        threadKey = threadKey,
        accountId = line,
        remoteAddress = sender,
        remoteDisplayName = "Alice",
        body = body,
        direction = direction,
        status = status,
        transport = transport,
        timestampMs = timestampMs,
        errorDetail = "",
    )

    /** A counter-join piece row: payload + optional space + "(n/m)". */
    private fun piece(
        id: String,
        payload: String,
        n: Int,
        m: Int,
        timestampMs: Long,
        spaceBeforeCounter: Boolean = true,
        sender: String = "alice@pbx.local",
        line: String = "acc-1",
    ): VoipMessage = msg(
        id = id,
        body = payload + if (spaceBeforeCounter) " ($n/$m)" else "($n/$m)",
        timestampMs = timestampMs,
        sender = sender,
        line = line,
    )

    private fun ids(items: List<MessageItemUi>): List<String> = items.map { it.id }

    private fun assertJoined(
        item: MessageItemUi,
        pieceIds: List<String>,
        text: String,
        timestampMs: Long,
        sender: String = "alice@pbx.local",
        line: String = "acc-1",
    ) {
        assertEquals("join:" + pieceIds.joinToString(","), item.id)
        assertEquals(text, item.body)
        assertEquals(timestampMs, item.timestampMs)
        assertFalse("joined bubble must render incoming", item.isOutgoing)
        assertEquals(MessageStatusKind.RECEIVED, item.status)
        assertEquals(line, item.accountId)
        assertEquals(sender, item.remoteAddress)
        assertEquals("", item.errorDetail)
    }

    // ------------------------------------------- complete set -> one joined bubble

    @Test
    fun completeInOrderThreePieceSetReplacesPiecesByOneJoinedBubble() {
        val rows = listOf(
            piece("p1", "Alpha beta", 1, 3, 1000L),
            piece("p2", " gamma delta", 2, 3, 1100L),
            piece("p3", " epsilon", 3, 3, 1200L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(1, items.size)
        val bubble = items.single()
        assertJoined(bubble, listOf("p1", "p2", "p3"), "Alpha beta gamma delta epsilon", 1000L)
    }

    @Test
    fun joinedBubbleEncodesPieceRowIdsInNOrderAndPieceOneTimestamp() {
        val rows = listOf(
            piece("z9", "third-ish", 3, 3, 3000L),
            piece("a1", "first ", 1, 3, 1000L),
            piece("m5", " middle", 2, 3, 2000L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(1, items.size)
        // ids in n order regardless of arrival order, timestamp = piece 1 (a1)
        assertJoined(items.single(), listOf("a1", "m5", "z9"), "first  middlethird-ish", 1000L)
    }

    // ------------------------------------------- incomplete set stays individual

    @Test
    fun missingPieceLeavesEveryPieceIndividualWithCounterVisible() {
        val rows = listOf(
            piece("q1", "one", 1, 4, 1000L),
            piece("q2", " two", 2, 4, 1100L),
            piece("q3", " three", 3, 4, 1200L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(3, items.size)
        assertEquals(listOf("q1", "q2", "q3"), ids(items))
        assertEquals(
            listOf("one (1/4)", " two (2/4)", " three (3/4)"),
            items.map { it.body },
        )
        for (item in items) {
            assertFalse(item.id.startsWith("join:"))
            assertFalse(item.isOutgoing)
            assertEquals(MessageStatusKind.RECEIVED, item.status)
        }
        assertEquals(listOf(1000L, 1100L, 1200L), items.map { it.timestampMs })
    }

    // ------------------------------------------- duplicate n closes open set unjoined

    @Test
    fun duplicatePieceTwoClosesOpenSetUnjoinedAllPiecesIndividual() {
        val rows = listOf(
            piece("d1", "dup", 1, 3, 1000L),
            piece("d2", " two", 2, 3, 1100L),
            piece("d3", " two-again", 2, 3, 1200L),
            piece("d4", " three", 3, 3, 1300L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(4, items.size)
        assertEquals(listOf("d1", "d2", "d3", "d4"), ids(items))
        assertEquals(
            listOf("dup (1/3)", " two (2/3)", " two-again (2/3)", " three (3/3)"),
            items.map { it.body },
        )
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    // ------------------------------------------- second set same m while open

    @Test
    fun secondSetPieceOneClosesOpenSetUnjoinedAndNewSetJoins() {
        val rows = listOf(
            piece("f1", "first", 1, 2, 1000L),
            piece("g1", "second", 1, 2, 1100L),
            piece("g2", " half", 2, 2, 1200L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(2, items.size)
        // the open set of f1 closed unjoined: f1 stays an individual bubble
        assertEquals("f1", items[0].id)
        assertEquals("first (1/2)", items[0].body)
        assertFalse(items[0].isOutgoing)
        // the second set completed and joins at its piece-1 position
        assertJoined(items[1], listOf("g1", "g2"), "second half", 1100L)
    }

    // ------------------------------------------- keyed: m / sender / line

    @Test
    fun differentMneverJoinsAcrossSets() {
        val rows = listOf(
            piece("a1", "A-one", 1, 2, 1000L),
            piece("b1", "B-one", 1, 3, 1100L),
            piece("a2", " A-two", 2, 2, 1200L),
            piece("b2", " B-two", 2, 3, 1300L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(3, items.size)
        assertJoined(items[0], listOf("a1", "a2"), "A-one A-two", 1000L)
        assertEquals("b1", items[1].id)
        assertEquals("B-one (1/3)", items[1].body)
        assertEquals("b2", items[2].id)
        assertEquals(" B-two (2/3)", items[2].body)
        assertEquals(1, ids(items).count { it.startsWith("join:") })
    }

    @Test
    fun differentSenderNeverJoinsAcrossRowsKeyedBySender() {
        val rows = listOf(
            piece("s1", "alice-one", 1, 2, 1000L, sender = "alice@pbx.local"),
            piece("s2", " bob-two", 2, 2, 1100L, sender = "bob@pbx.local"),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(2, items.size)
        assertEquals(listOf("s1", "s2"), ids(items))
        assertEquals(listOf("alice-one (1/2)", " bob-two (2/2)"), items.map { it.body })
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    @Test
    fun differentLineNeverJoinsAcrossRowsKeyedByLine() {
        val rows = listOf(
            piece("l1", "line-one", 1, 2, 1000L, line = "acc-1"),
            piece("l2", " line-two", 2, 2, 1100L, line = "acc-2"),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(2, items.size)
        assertEquals(listOf("l1", "l2"), ids(items))
        assertEquals(listOf("line-one (1/2)", " line-two (2/2)"), items.map { it.body })
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    // ------------------------------------------- outgoing pieces never join

    @Test
    fun outgoingPiecesWithCountersNeverJoinAndStayIndividualInOrder() {
        val rows = listOf(
            piece("o1", "out-one", 1, 2, 1000L).let {
                it.copy(direction = VoipMessageDirection.OUTGOING, status = VoipMessageStatus.SENT)
            },
            piece("o2", " out-two", 2, 2, 1100L).let {
                it.copy(direction = VoipMessageDirection.OUTGOING, status = VoipMessageStatus.SENT)
            },
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(2, items.size)
        assertEquals(listOf("o1", "o2"), ids(items))
        assertEquals(listOf("out-one (1/2)", " out-two (2/2)"), items.map { it.body })
        assertTrue(items.all { it.isOutgoing })
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    @Test
    fun outgoingPieceNeverJoinsIncomingPieceOfSameSet() {
        val rows = listOf(
            piece("i1", "in-one", 1, 2, 1000L),
            piece("o9", " out-nine", 2, 2, 1100L).let {
                it.copy(direction = VoipMessageDirection.OUTGOING, status = VoipMessageStatus.SENT)
            },
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(2, items.size)
        assertEquals(listOf("i1", "o9"), ids(items))
        assertEquals(listOf("in-one (1/2)", " out-nine (2/2)"), items.map { it.body })
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    // ------------------------------------------- VOIP_SMS_GATEWAY rows never join

    @Test
    fun voipSmsGatewayIncomingRowsNeverJoinAndStayIndividual() {
        val rows = listOf(
            piece("gw1", "gw-one", 1, 2, 1000L).let {
                it.copy(transport = VoipMessageTransport.VOIP_SMS_GATEWAY)
            },
            piece("gw2", " gw-two", 2, 2, 1100L).let {
                it.copy(transport = VoipMessageTransport.VOIP_SMS_GATEWAY)
            },
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(2, items.size)
        assertEquals(listOf("gw1", "gw2"), ids(items))
        assertEquals(listOf("gw-one (1/2)", " gw-two (2/2)"), items.map { it.body })
        assertFalse(items.all { it.isOutgoing })
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    @Test
    fun voipSmsGatewayPieceNeverJoinsSipPieceOfSameSet() {
        val rows = listOf(
            piece("sip1", "sip-one", 1, 2, 1000L),
            piece("gwp", " gw-piece", 2, 2, 1100L).let {
                it.copy(transport = VoipMessageTransport.VOIP_SMS_GATEWAY)
            },
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(2, items.size)
        assertEquals(listOf("sip1", "gwp"), ids(items))
        assertEquals(listOf("sip-one (1/2)", " gw-piece (2/2)"), items.map { it.body })
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    // ------------------------------------------- non-candidates stay individual

    @Test
    fun nonCandidateNaturalTextEndingRegexLikeStaysIndividual() {
        val rows = listOf(
            msg("n1", "Hello there", 1000L),
            msg("n2", "(1/1)", 1100L),
            msg("n3", "(0/2)", 1200L),
            msg("n4", "(3/2)", 1300L),
            msg("n5", "(21/22)", 1400L),
            msg("n6", "see (1/2", 1500L),
            msg("n7", "mid (1/2) text", 1600L),
            msg("n8", "(1/2) ", 1700L),
            msg("n9", "( 1/2)", 1800L),
            msg("n10", "(01/1)", 1900L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(10, items.size)
        assertEquals(rows.map { it.id }, ids(items))
        assertEquals(rows.map { it.body }, items.map { it.body })
        assertEquals(rows.map { it.timestampMs }, items.map { it.timestampMs })
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    @Test
    fun nonCandidatePairNeverJoinsEvenWhenCountersWouldMatchShape() {
        val rows = listOf(
            msg("c1", "(1/1)", 1000L),
            msg("c2", "(1/1)", 1100L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(2, items.size)
        assertEquals(listOf("(1/1)", "(1/1)"), items.map { it.body })
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    // ------------------------------------------- whitespace byte-exactness

    @Test
    fun whitespacePayloadPreservedByteExactInJoinedText() {
        val rows = listOf(
            piece("w1", "A  B\tC \r\nD", 1, 2, 1000L),
            piece("w2", "\nE  F", 2, 2, 1100L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(1, items.size)
        assertJoined(items.single(), listOf("w1", "w2"), "A  B\tC \r\nD\nE  F", 1000L)
    }

    @Test
    fun trailingSpacesBeforeCounterAndTabPayloadsKeptInJoinedText() {
        val rows = listOf(
            piece("t1", "trailing  ", 1, 2, 1000L),
            piece("t2", " end", 2, 2, 1100L, spaceBeforeCounter = false),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(1, items.size)
        // piece bodies: "trailing   (1/2)" and " end(2/2)"; counters removed exactly
        assertJoined(items.single(), listOf("t1", "t2"), "trailing   end", 1000L)
    }

    @Test
    fun crlfAndLfUntouchedInPieceBubblesUntilComplete() {
        val rows = listOf(
            piece("r1", "crlf\r\nline", 1, 3, 1000L),
            piece("r2", "lf\nline", 2, 3, 1100L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(2, items.size)
        assertEquals(listOf("crlf\r\nline (1/3)", "lf\nline (2/3)"), items.map { it.body })
        assertTrue(ids(items).none { it.startsWith("join:") })
    }

    // ------------------------------------------- order around a joined set

    @Test
    fun nonJoinedRowsKeepRelativeOrderAroundJoinedSet() {
        val rows = listOf(
            msg("f0", "before", 950L),
            piece("p1", "one", 1, 3, 1000L),
            msg("f1", "between-a", 1100L),
            piece("p2", " two", 2, 3, 1200L),
            msg("f2", "between-b", 1300L),
            piece("p3", " three", 3, 3, 1400L),
            msg("f3", "after", 1500L),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(5, items.size)
        assertEquals(
            listOf("f0", "join:p1,p2,p3", "f1", "f2", "f3"),
            ids(items),
        )
        assertEquals("before", items[0].body)
        assertJoined(items[1], listOf("p1", "p2", "p3"), "one two three", 1000L)
        assertEquals(listOf("between-a", "between-b", "after"), items.subList(2, 5).map { it.body })
        assertEquals(listOf(1100L, 1300L, 1500L), items.subList(2, 5).map { it.timestampMs })
        assertEquals(listOf("f1", "f2", "f3"), items.subList(2, 5).map { it.id })
    }

    @Test
    fun joinPresentationKeepsStoredOrderWhenTheClockJumpedBack() {
        // #609: stored order is the display order; the wall clock is not.
        val rows = listOf(
            msg("m1", "before", 900_000),
            msg("p1", "a (1/2)", 500_000),
            msg("p2", "b (2/2)", 500_100),
            msg("m2", "after", 400_000),
        )
        val items = rows.toJoinPresentedItems()
        assertEquals(listOf("before", "ab", "after"), items.map { it.body })
    }

    // ------------------------------------------- pieces out of order, on screen

    private val shuffled = listOf(
        piece("p3", " three", 3, 3, 1000L),
        msg("f1", "between", 1050L),
        piece("p1", "one", 1, 3, 1100L),
        piece("p2", " two", 2, 3, 1200L),
    )

    @Test
    fun outOfOrderSetJoinsAtPieceOne() {
        val items = shuffled.toJoinPresentedItems()
        assertEquals(listOf("f1", "join:p1,p2,p3"), ids(items))
        assertEquals("one two three", items[1].body)
    }

    @Test
    fun stagesShowReceivedOrderThenNumberOrderThenOneBubbleWithTheKeyOfPieceOne() {
        val id = "join:p1,p2,p3"
        val received = shuffled.toJoinPresentedItems(mapOf(id to JoinStage.AS_RECEIVED))
        assertEquals(listOf("p3", "f1", "p1", "p2"), ids(received))
        val ordered = shuffled.toJoinPresentedItems(mapOf(id to JoinStage.ORDERED))
        assertEquals(listOf("f1", "p1", "p2", "p3"), ids(ordered))
        assertEquals("one (1/3)", ordered[1].body)
        val joined = shuffled.toJoinPresentedItems(mapOf(id to JoinStage.JOINED))
        assertEquals(shuffled.toJoinPresentedItems(), joined)
        assertEquals(ordered[1].stableKey, joined[1].stableKey)
        assertEquals(received.map { it.stableKey }.toSet(), ordered.map { it.stableKey }.toSet())
    }

    @Test
    fun onlyATextCompletedOnScreenRearranges() {
        val watcher = JoinWatcher()
        assertEquals(emptyList<String>(), watcher.newlyJoined(emptyList()))
        assertEquals("history load", emptyList<String>(), watcher.newlyJoined(shuffled))

        val open = JoinWatcher()
        open.newlyJoined(shuffled.dropLast(1))
        assertEquals(listOf("join:p1,p2,p3"), open.newlyJoined(shuffled))
        assertEquals("once", emptyList<String>(), open.newlyJoined(shuffled + msg("f2", "later", 1300L)))
    }

    @Test
    fun originalPiecesOfAJoinedBubbleAreTheStoredRowsAsTheyArrived() {
        val items = shuffled.toJoinPresentedItems()
        assertEquals(listOf(" three (3/3)", "one (1/3)", " two (2/3)"), shuffled.originalPiecesOf(items[1]).map { it.body })
        assertEquals(emptyList<MessageItemUi>(), shuffled.originalPiecesOf(items[0]))
    }
}
