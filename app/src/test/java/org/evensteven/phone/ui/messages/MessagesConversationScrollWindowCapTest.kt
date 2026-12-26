package org.evensteven.phone.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #1118 window-cap rows for `conversationScrollDecision`: a conversation
 * past the 200-message load window (`getMessagesForThread` default limit) keeps
 * the same item count when a message arrives (oldest drops out), so the
 * scroll trigger must key on the newest message identity change, not on count
 * growth. Pure function, host JVM.
 *
 * Fixture: 200 items in the window, cap rotation keeps exactly 200
 * (same size, newest identity changed).
 */
class MessagesConversationScrollWindowCapTest {

    private fun decision(
        previousSize: Int? = null,
        newSize: Int = 0,
        wasAtBottom: Boolean = true,
        lastItemIsOwn: Boolean = false,
        newestChanged: Boolean = false,
        previousNewestGone: Boolean = false
    ): Boolean = conversationScrollDecision(
        previousSize, newSize, wasAtBottom, lastItemIsOwn, newestChanged, previousNewestGone
    )

    @Test
    fun capWindowIncomingAtBottomScrollsToNewest() {
        // 200 -> 200: oldest dropped, new incoming is the newest message.
        assertEquals(true, decision(previousSize = 200, newSize = 200, wasAtBottom = true, newestChanged = true))
    }

    @Test
    fun capWindowOwnSendScrollsEvenWhenScrolledUp() {
        // Own outgoing bubble lands at the cap: must reach the bottom even if
        // the user was reading older messages.
        assertEquals(true, decision(previousSize = 200, newSize = 200, wasAtBottom = false, lastItemIsOwn = true, newestChanged = true))
    }

    @Test
    fun capWindowIncomingScrolledUpStays() {
        assertEquals(false, decision(previousSize = 200, newSize = 200, wasAtBottom = false, lastItemIsOwn = false, newestChanged = true))
    }

    @Test
    fun capWindowDeleteNewestNeverScrollsEvenAtBottom() {
        // The newest message itself was removed: the list must not jump to the bottom.
        assertEquals(false, decision(previousSize = 200, newSize = 200, wasAtBottom = true, lastItemIsOwn = false, newestChanged = true, previousNewestGone = true))
        assertEquals(false, decision(previousSize = 200, newSize = 200, wasAtBottom = true, lastItemIsOwn = true, newestChanged = true, previousNewestGone = true))
    }

    @Test
    fun capWindowStatusTickSameIdentityNeverScrolls() {
        // Same size, same newest identity (status tick): never scroll.
        assertEquals(false, decision(previousSize = 200, newSize = 200, wasAtBottom = true, lastItemIsOwn = true, newestChanged = false))
    }

    @Test
    fun shortConversationGrowthRowsUnchanged() {
        // Regression: below the cap the count grows and the pinned rows hold.
        assertEquals(true, decision(previousSize = 25, newSize = 26, wasAtBottom = true, newestChanged = true))
        assertEquals(false, decision(previousSize = 25, newSize = 26, wasAtBottom = false, lastItemIsOwn = false, newestChanged = true))
        assertEquals(true, decision(previousSize = 25, newSize = 26, wasAtBottom = false, lastItemIsOwn = true, newestChanged = true))
        assertEquals(false, decision(previousSize = 26, newSize = 25, wasAtBottom = true, lastItemIsOwn = true, newestChanged = true))
    }
}
