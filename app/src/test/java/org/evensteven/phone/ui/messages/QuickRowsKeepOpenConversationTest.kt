package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * A conversation with only picture messages is not in the quick, texts-only
 * read. Opening it marks it read, which reloads the list; the quick rows of
 * that reload must not take the open conversation off the screen.
 */
class QuickRowsKeepOpenConversationTest {

    private fun thread(key: String) = VoipConversation(
        threadKey = key,
        accountId = "carrier",
        remoteAddress = "+15550000001",
        remoteDisplayName = "Peer",
        lastMessagePreview = key,
        lastTimestampMs = 1_700_000_000_000L,
        unreadCount = 0,
        transport = VoipMessageTransport.CARRIER_SMS,
    )

    private val pictures = thread("pictures-only")
    private val texts = thread("texts")

    /** Every list the screen shows during one reload, in order. */
    private fun reload(
        shown: List<VoipConversation>,
        quick: List<VoipConversation>,
        full: List<VoipConversation>,
        textsReadable: Boolean = true,
        accessOff: Boolean = false,
    ): List<List<VoipConversation>> = runBlocking {
        val screens = mutableListOf(shown)
        val decision = runCarrierReadAttempt(
            gen = 1,
            currentGen = { 1 },
            timedOutNow = { false },
            loadingNow = { true },
            applyTimeout = { _, _, _ -> },
            quickRead = { quick },
            onQuickRows = { screens += rowsAfterQuickRead(screens.last(), it, textsReadable) },
            fullRead = { full to emptyList() },
            holderAvailable = { true },
            accessOff = accessOff,
            timeLimitMs = 10_000,
        )
        applyCarrierReadDecision(decision, { screens += it }, {}, {}, {})
        screens
    }

    @Test
    fun aPicturesOnlyConversationIsOnEveryScreenOfAReload() {
        val screens = reload(listOf(pictures, texts), quick = listOf(texts), full = listOf(pictures, texts))
        assertTrue(screens.toString(), screens.all { pictures in it })
    }

    @Test
    fun aPhoneWithOnlyPictureMessagesNeverShowsAnEmptyListDuringAReload() {
        val screens = reload(listOf(pictures), quick = emptyList(), full = listOf(pictures))
        assertTrue(screens.toString(), screens.none { it.isEmpty() })
    }

    @Test
    fun theFirstOpeningStillShowsTextsBeforeTheFullRead() {
        val screens = reload(emptyList(), quick = listOf(texts), full = listOf(pictures, texts))
        assertEquals(listOf(emptyList(), listOf(texts), listOf(pictures, texts)), screens)
    }

    @Test
    fun aNewConversationArrivesAndADeletedOneLeavesWithTheFullRead() {
        val new = thread("new")
        val screens = reload(listOf(pictures, texts), quick = listOf(new), full = listOf(new, pictures))
        assertEquals(listOf(new, pictures), screens.last())
    }

    @Test
    fun rowsLeaveAtOnceWhenRoleOrConsentIsGone() {
        val screens = reload(listOf(pictures, texts), quick = emptyList(), full = emptyList(), textsReadable = false)
        assertEquals(emptyList<VoipConversation>(), screens[1])
    }

    @Test
    fun rowsLeaveAtOnceWhenAccessIsOff() {
        val screens = reload(
            listOf(pictures), quick = emptyList(), full = emptyList(), textsReadable = false, accessOff = true,
        )
        assertEquals(emptyList<VoipConversation>(), screens.last())
    }
}
