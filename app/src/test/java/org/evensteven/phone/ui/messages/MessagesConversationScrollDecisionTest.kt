package org.evensteven.phone.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #1118 decision table for `conversationScrollDecision`: when an open
 * conversation may jump to its bottom. Pure function, no Compose runtime, so
 * these run on the host JVM.
 *
 * Rows pinned (brief #1118): first load, increase+atBottom, increase+scrolledUp
 * incoming, increase+scrolledUp own, decrease (delete), same size, empty.
 */
class MessagesConversationScrollDecisionTest {

    private fun decision(
        previousSize: Int? = null,
        newSize: Int = 0,
        wasAtBottom: Boolean = true,
        lastItemIsOwn: Boolean = false,
        newestChanged: Boolean = true,
        previousNewestGone: Boolean = false
    ): Boolean = conversationScrollDecision(
        previousSize, newSize, wasAtBottom, lastItemIsOwn, newestChanged, previousNewestGone
    )

    @Test
    fun firstLoadOpensAtTheNewestMessage() {
        // prev null = the thread just opened / reopened: go to the bottom, even
        // before any layout has settled and whatever the last bubble is.
        assertEquals(true, decision(previousSize = null, newSize = 1, wasAtBottom = false, lastItemIsOwn = false))
        assertEquals(true, decision(previousSize = null, newSize = 7, wasAtBottom = true))
        assertEquals(true, decision(previousSize = null, newSize = 3, wasAtBottom = false, lastItemIsOwn = true))
    }

    @Test
    fun increaseAtBottomScrolls() {
        assertEquals(true, decision(previousSize = 2, newSize = 3, wasAtBottom = true, lastItemIsOwn = false))
        assertEquals(true, decision(previousSize = 0, newSize = 1, wasAtBottom = true))
        assertEquals(true, decision(previousSize = 9, newSize = 10, wasAtBottom = true, lastItemIsOwn = true))
    }

    @Test
    fun increaseScrolledUpIncomingStays() {
        assertEquals(false, decision(previousSize = 2, newSize = 3, wasAtBottom = false, lastItemIsOwn = false))
        assertEquals(false, decision(previousSize = 0, newSize = 5, wasAtBottom = false))
    }

    @Test
    fun increaseScrolledUpOwnSendScrolls() {
        // The user sent it: their own outgoing bubble landing must reach the bottom.
        assertEquals(true, decision(previousSize = 2, newSize = 3, wasAtBottom = false, lastItemIsOwn = true))
        assertEquals(true, decision(previousSize = 0, newSize = 1, wasAtBottom = false, lastItemIsOwn = true))
    }

    @Test
    fun decreaseDeleteNeverScrolls() {
        assertEquals(false, decision(previousSize = 5, newSize = 4, wasAtBottom = true, lastItemIsOwn = false))
        assertEquals(false, decision(previousSize = 5, newSize = 4, wasAtBottom = true, lastItemIsOwn = true))
        assertEquals(false, decision(previousSize = 5, newSize = 0, wasAtBottom = true))
        assertEquals(false, decision(previousSize = 1, newSize = 0, wasAtBottom = false, lastItemIsOwn = true))
        assertEquals(false, decision(previousSize = 3, newSize = 1, wasAtBottom = false))
    }

    @Test
    fun sameSizeStatusTicksNeverScroll() {
        // Same size AND same newest identity (a status tick): never scroll.
        assertEquals(false, decision(previousSize = 4, newSize = 4, wasAtBottom = true, lastItemIsOwn = false, newestChanged = false))
        assertEquals(false, decision(previousSize = 4, newSize = 4, wasAtBottom = true, lastItemIsOwn = true, newestChanged = false))
        assertEquals(false, decision(previousSize = 0, newSize = 0, wasAtBottom = true, newestChanged = false))
    }

    @Test
    fun emptyListNeverScrolls() {
        assertEquals(false, decision(previousSize = null, newSize = 0))
        assertEquals(false, decision(previousSize = 5, newSize = 0, wasAtBottom = true))
        assertEquals(false, decision(previousSize = 0, newSize = 0))
    }
}
