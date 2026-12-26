package org.evensteven.phone.ui.messages

import androidx.compose.foundation.layout.Column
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
 * Issue #1118 window-cap list-host cases: a conversation past the 200-message
 * load window keeps the same item count when a message arrives (oldest drops
 * out), so count growth can no longer trigger the scroll. Same host and
 * conventions as MessagesConversationScrollTest; the window rotation keeps
 * exactly 200 items with a changed newest identity.
 */
class MessagesConversationScrollWindowCapTest {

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

    /** Window rotation at the cap: oldest drops, new message becomes newest, count stays 200. */
    private fun rotate(items: List<MessageItemUi>, incoming: MessageItemUi): List<MessageItemUi> =
        (items.drop(1) + incoming).take(200)

    private fun windowItems(count: Int = 200): List<MessageItemUi> = List(count) { bubble(it) }

    @Composable
    private fun conversationHost(
        itemsState: MutableState<List<MessageItemUi>>,
        listState: LazyListState,
        threadKeyState: MutableState<String> = mutableStateOf("acc-1|alice@pbx.local")
    ) {
        MaterialTheme {
            Column(Modifier.height(350.dp).fillMaxWidth()) {
                ConversationScrollToBottom(
                    items = itemsState.value,
                    listState = listState,
                    threadKey = threadKeyState.value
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
    fun capWindowIncomingAtBottomStaysAtBottomAndShowsNewest() {
        val listState = LazyListState()
        val itemsState: MutableState<List<MessageItemUi>> = mutableStateOf(windowItems())
        composeRule.setContent { conversationHost(itemsState, listState) }
        awaitIdle { atEnd(listState) }
        composeRule.onNodeWithText("row 199").assertIsDisplayed()

        composeRule.runOnIdle {
            itemsState.value = rotate(itemsState.value, bubble(200, body = "row 200 incoming"))
        }
        awaitIdle { atEnd(listState) }
        composeRule.onNodeWithText("row 200 incoming").assertIsDisplayed()
    }

    @Test
    fun capWindowIncomingScrolledUpPreservesPosition() {
        val listState = LazyListState()
        val itemsState: MutableState<List<MessageItemUi>> = mutableStateOf(windowItems())
        composeRule.setContent { conversationHost(itemsState, listState) }
        awaitIdle { atEnd(listState) }
        runBlocking { listState.scrollToItem(5) }
        composeRule.waitForIdle()
        assertEquals(5, listState.firstVisibleItemIndex)

        composeRule.runOnIdle {
            itemsState.value = rotate(itemsState.value, bubble(200, body = "row 200 incoming"))
        }
        composeRule.waitForIdle()
        // The rotated-out oldest row sat above the viewport: the reader's row
        // keeps its place on screen, its index shifts with the removed item.
        assertEquals(4, listState.firstVisibleItemIndex)
        composeRule.onNodeWithText("row 5").assertIsDisplayed()
        assertFalse(atEnd(listState))
    }

    @Test
    fun capWindowOwnSendScrolledUpGoesToBottom() {
        val listState = LazyListState()
        val itemsState: MutableState<List<MessageItemUi>> = mutableStateOf(windowItems())
        composeRule.setContent { conversationHost(itemsState, listState) }
        awaitIdle { atEnd(listState) }
        runBlocking { listState.scrollToItem(5) }
        composeRule.waitForIdle()
        assertEquals(5, listState.firstVisibleItemIndex)

        composeRule.runOnIdle {
            itemsState.value = rotate(itemsState.value, bubble(200, outgoing = true, body = "row 200 own"))
        }
        awaitIdle { atEnd(listState) }
        composeRule.onNodeWithText("row 200 own").assertIsDisplayed()
    }
}
