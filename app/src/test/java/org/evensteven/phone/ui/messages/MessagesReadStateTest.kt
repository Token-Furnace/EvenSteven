package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NEW / UNREAD / READ classification for the Messages thread list.
 *
 * NEW: the thread's latest message was not the one recorded as seen in
 * the list at the previous visit (it arrived since). UNREAD: that same
 * latest message was seen in the list before but the conversation was
 * never opened (opening clears the unread count on both transports).
 * READ: no unread messages. Classification rides on the existing
 * unreadCount — SIP `is_read` rows and the SIM provider's own read
 * flags — never on a second read flag.
 */
class MessagesReadStateTest {

    private fun item(
        threadKey: String = "t1",
        unreadCount: Int = 0,
        lastMessageId: String = "",
        readState: ThreadReadState = ThreadReadState.READ,
    ): ThreadListItemUi = ThreadListItemUi(
        threadKey = threadKey,
        accountId = "acc",
        remoteAddress = "peer",
        remoteDisplayName = "Peer",
        title = "Peer",
        preview = "hi",
        initial = "P",
        unreadCount = unreadCount,
        timestampMs = 1_700_000_000_000L,
        accountLabel = "SIP",
        registrationKind = RegistrationKind.REGISTERED,
        lastMessageId = lastMessageId,
        readState = readState,
    )

    // ── threadReadState ────────────────────────────────────────────────

    @Test
    fun noUnreadIsReadEvenWhenNeverSeen() {
        assertEquals(
            ThreadReadState.READ,
            threadReadState(0, "t1", "m9", emptyMap()),
        )
        assertEquals(
            ThreadReadState.READ,
            threadReadState(0, "t1", "m9", mapOf("t1" to "m9")),
        )
        assertEquals(
            ThreadReadState.READ,
            threadReadState(-1, "t1", "m9", emptyMap()),
        )
    }

    @Test
    fun unreadWithSameSeenLastMessageIsUnread() {
        assertEquals(
            ThreadReadState.UNREAD,
            threadReadState(2, "t1", "m9", mapOf("t1" to "m9")),
        )
    }

    @Test
    fun unreadWithDifferentSeenLastMessageIsNew() {
        assertEquals(
            ThreadReadState.NEW,
            threadReadState(1, "t1", "m9", mapOf("t1" to "m8")),
        )
    }

    @Test
    fun unreadNeverSeenIsNew() {
        assertEquals(
            ThreadReadState.NEW,
            threadReadState(1, "t1", "m9", emptyMap()),
        )
        // Another thread's seen record does not count for this one.
        assertEquals(
            ThreadReadState.NEW,
            threadReadState(1, "t1", "m9", mapOf("t2" to "m9")),
        )
    }

    @Test
    fun unreadWithoutLastMessageIdIsNew() {
        assertEquals(
            ThreadReadState.NEW,
            threadReadState(1, "t1", "", mapOf("t1" to "")),
        )
    }

    // ── allCaughtUp ────────────────────────────────────────────────────

    @Test
    fun allCaughtUpOnEmptyAndAllReadLists() {
        assertTrue(emptyList<ThreadListItemUi>().allCaughtUp())
        assertTrue(
            listOf(
                item("t1", unreadCount = 0, readState = ThreadReadState.READ),
                item("t2", unreadCount = 0, lastMessageId = "m1", readState = ThreadReadState.READ),
            ).allCaughtUp()
        )
    }

    @Test
    fun oneNewOrUnreadThreadBreaksAllCaughtUp() {
        assertFalse(
            listOf(item("t1", unreadCount = 1, readState = ThreadReadState.NEW)).allCaughtUp()
        )
        assertFalse(
            listOf(
                item("t1", unreadCount = 0, readState = ThreadReadState.READ),
                item("t2", unreadCount = 3, readState = ThreadReadState.UNREAD),
            ).allCaughtUp()
        )
    }

    // ── seenSnapshotFor ────────────────────────────────────────────────

    @Test
    fun seenSnapshotKeepsNonEmptyIdsKeyedByThread() {
        assertEquals(
            mapOf("t1" to "m1", "t3" to "m3"),
            seenSnapshotFor(
                listOf(
                    item("t1", lastMessageId = "m1"),
                    item("t2", lastMessageId = ""),
                    item("t3", lastMessageId = "m3"),
                )
            ),
        )
        assertEquals(emptyMap<String, String>(), seenSnapshotFor(emptyList()))
    }

    // ── MemorySeenThreadStore ──────────────────────────────────────────

    @Test
    fun memorySeenStoreRoundTripsAndIgnoresBlankIds() {
        val store = MemorySeenThreadStore()
        assertEquals(emptyMap<String, String>(), store.seenSnapshot())

        store.saveSeen("t1", "m1")
        store.saveSeen("t2", "")
        assertEquals(mapOf("t1" to "m1"), store.seenSnapshot())

        store.saveSeen("t1", "m2")
        assertEquals(mapOf("t1" to "m2"), store.seenSnapshot())
    }

    @Test
    fun memorySeenSnapshotIsACopy() {
        val store = MemorySeenThreadStore()
        store.saveSeen("t1", "m1")
        val snapshot = store.seenSnapshot()
        store.saveSeen("t1", "m2")
        store.saveSeen("t2", "m9")
        assertEquals(mapOf("t1" to "m1"), snapshot)
    }

    // ── mapping from VoipConversation ──────────────────────────────────

    private fun conversation(
        threadKey: String = "t1",
        unreadCount: Int = 0,
        lastMessageId: String? = "m1",
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
    ): VoipConversation = VoipConversation(
        threadKey = threadKey,
        accountId = "acc",
        remoteAddress = "peer",
        remoteDisplayName = "Peer",
        lastMessagePreview = "hi",
        lastTimestampMs = 1_700_000_000_000L,
        unreadCount = unreadCount,
        transport = transport,
        lastMessageId = lastMessageId,
    )

    @Test
    fun mappingCarriesLastMessageIdAndClassifies() {
        val unread = conversation(unreadCount = 2, lastMessageId = "m7")

        val unseen = unread.toThreadListItemUi("SIP", RegistrationKind.REGISTERED)
        assertEquals("m7", unseen.lastMessageId)
        assertEquals(ThreadReadState.NEW, unseen.readState)

        val seen = unread.toThreadListItemUi(
            "SIP", RegistrationKind.REGISTERED,
            seenLastMessageIdByThread = mapOf("t1" to "m7"),
        )
        assertEquals(ThreadReadState.UNREAD, seen.readState)

        val read = conversation(unreadCount = 0, lastMessageId = "m7")
            .toThreadListItemUi("SIP", RegistrationKind.REGISTERED)
        assertEquals(ThreadReadState.READ, read.readState)
    }

    @Test
    fun mappingStubConversationFallsBackToThreadKeyIdentity() {
        // MMS registry stubs carry no row id; the model names the
        // threadKey as their identity, so they can still go NEW -> UNREAD.
        val stub = conversation(threadKey = "mms:9", unreadCount = 1, lastMessageId = null)
        val first = stub.toThreadListItemUi("SIM", RegistrationKind.UNREGISTERED)
        assertEquals("mms:9", first.lastMessageId)
        assertEquals(ThreadReadState.NEW, first.readState)

        val second = stub.toThreadListItemUi(
            "SIM", RegistrationKind.UNREGISTERED,
            seenLastMessageIdByThread = seenSnapshotFor(listOf(first)),
        )
        assertEquals(ThreadReadState.UNREAD, second.readState)
    }

    @Test
    fun mappingListPassesSeenSnapshotThroughForSimAndSipAlike() {
        val conversations = listOf(
            conversation("sip1", unreadCount = 1, lastMessageId = "s1"),
            conversation(
                "carrier:1|555", unreadCount = 4, lastMessageId = "carrier:42",
                transport = VoipMessageTransport.CARRIER_SMS,
            ),
        )
        val items = conversations.toThreadListItems(
            sipAccounts = emptyList(),
            sipStatuses = emptyMap(),
            carrierAccountLabel = "SIM",
            seenLastMessageIdByThread = mapOf("carrier:1|555" to "carrier:42"),
        )
        assertEquals(ThreadReadState.NEW, items[0].readState)
        assertEquals(ThreadReadState.UNREAD, items[1].readState)
        assertFalse(items.allCaughtUp())
    }
}
