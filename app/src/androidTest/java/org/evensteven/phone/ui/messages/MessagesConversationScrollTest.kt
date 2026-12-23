package org.evensteven.phone.ui.messages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Issue #1118 list-host cases for the conversation scroll wiring: open goes to
 * the newest message, an incoming message scrolls only when already at the
 * bottom, delete never moves the list, and the user's own outgoing message goes
 * to the bottom even when scrolled up reading older messages.
 *
 * Single setContent per test, state-driven items (mirroring
 * MessagesThreadDeleteConfirmTest / RecentsListScrollTest); the extracted scroll
 * composable [ConversationScrollToBottom] is driven exactly as MessageThreadSheet
 * drives it, with the same hoisted listState the sheet hands to ThreadConversation.
 */
class MessagesConversationScrollTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun bubble(
        index: Int,
        outgoing: Boolean = false,
        body: String = "row $index"
    ): MessageItemUi = MessageItemUi(
        stableKey = "k$index",
        id = "m$index",
        accountId = "acc-1",
        remoteAddress = "alice@pbx.local",
        body = body,
        isOutgoing = outgoing,
        status = if (outgoing) MessageStatusKind.SENT else MessageStatusKind.RECEIVED,
        errorDetail = "",
        timestampMs = 1_000L + index
    )

    private fun overflowItems(count: Int = 20): List<MessageItemUi> = List(count) { bubble(it) }

    @Composable
    private fun conversationHost(
        itemsState: MutableState<List<MessageItemUi>>,
        listState: LazyListState,
        threadKey: String = "acc-1|alice@pbx.local"
    ) {
        MaterialTheme {
            Box(Modifier.height(350.dp).fillMaxWidth()) {
                ConversationScrollToBottom(
                    items = itemsState.value,
                    listState = listState,
                    threadKey = threadKey
                )
                ThreadConversation(
                    title = "Alice",
                    headerSubtitle = "SIP • alice@pbx.local",
                    registrationKind = RegistrationKind.REGISTERED,
                    bannerText = null,
                    canCall = false,
                    items = itemsState.value,
                    listState = listState,
                    isOnline = true,
                    onCall = {},
                    onDeleteThread = {},
                    onLongPressMessage = {},
                    onRetryMessage = {}
                )
            }
        }
    }

    /** Bounded wait so a still-animating settle cannot flake the assert. */
    private fun awaitIdle(condition: () -> Boolean) {
        var attempts = 0
        while (attempts++ < 120) {
            composeRule.waitForIdle()
            if (condition()) return
        }
        assertTrue("condition not met within the wait budget", condition())
    }

    private fun atEnd(listState: LazyListState): Boolean = !listState.canScrollForward

    @Test
    fun openGoesToTheNewestMessage() {
        val listState = LazyListState()
        val itemsState: MutableState<List<MessageItemUi>> = mutableStateOf(overflowItems())
        composeRule.setContent { conversationHost(itemsState, listState) }
        awaitIdle { atEnd(listState) }
        composeRule.onNodeWithText("row 19").assertIsDisplayed()
    }

    @Test
    fun incomingAtBottomStaysAtBottom() {
        val listState = LazyListState()
        val itemsState: MutableState<List<MessageItemUi>> = mutableStateOf(overflowItems())
        composeRule.setContent { conversationHost(itemsState, listState) }
        awaitIdle { atEnd(listState) }
        composeRule.runOnIdle {
            itemsState.value = itemsState.value + bubble(20, body = "row 20")
        }
        awaitIdle { atEnd(listState) }
        composeRule.onNodeWithText("row 20").assertIsDisplayed()
    }

    @Test
    fun incomingScrolledUpPreservesExactPosition() {
        val listState = LazyListState()
        val itemsState: MutableState<List<MessageItemUi>> = mutableStateOf(overflowItems())
        composeRule.setContent { conversationHost(itemsState, listState) }
        awaitIdle { atEnd(listState) }
        runBlocking { listState.scrollToItem(5) }
        composeRule.waitForIdle()
        assertEquals(5, listState.firstVisibleItemIndex)

        composeRule.runOnIdle {
            itemsState.value = itemsState.value + bubble(20, body = "row 20 incoming")
        }
        composeRule.waitForIdle()
        // The reader stays on row 5: no jump to the bottom, exact index kept.
        assertEquals(5, listState.firstVisibleItemIndex)
        composeRule.onNodeWithText("row 5").assertIsDisplayed()
        assertFalse(atEnd(listState))
    }

    @Test
    fun deleteScrolledUpPreservesExactPosition() {
        val listState = LazyListState()
        val itemsState: MutableState<List<MessageItemUi>> = mutableStateOf(overflowItems())
        composeRule.setContent { conversationHost(itemsState, listState) }
        awaitIdle { atEnd(listState) }
        runBlocking { listState.scrollToItem(5) }
        composeRule.waitForIdle()
        assertEquals(5, listState.firstVisibleItemIndex)

        composeRule.runOnIdle {
            itemsState.value = itemsState.value.filterIndexed { index, _ -> index != 2 }
        }
        composeRule.waitForIdle()
        // The deleted row sat above the viewport: the list must not move, the
        // reader's row keeps its place (its index shifts with the removed item).
        assertEquals(4, listState.firstVisibleItemIndex)
        composeRule.onNodeWithText("row 5").assertIsDisplayed()
        assertFalse(atEnd(listState))
    }

    @Test
    fun ownSendScrolledUpGoesToBottom() {
        val listState = LazyListState()
        val itemsState: MutableState<List<MessageItemUi>> = mutableStateOf(overflowItems())
        composeRule.setContent { conversationHost(itemsState, listState) }
        awaitIdle { atEnd(listState) }
        runBlocking { listState.scrollToItem(5) }
        composeRule.waitForIdle()
        assertEquals(5, listState.firstVisibleItemIndex)

        composeRule.runOnIdle {
            itemsState.value = itemsState.value + bubble(20, outgoing = true, body = "row 20 own")
        }
        awaitIdle { atEnd(listState) }
        composeRule.onNodeWithText("row 20 own").assertIsDisplayed()
    }
}
