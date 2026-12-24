package org.evensteven.phone.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.evensteven.phone.ui.messages.RegistrationKind
import org.evensteven.phone.ui.messages.ThreadList
import org.evensteven.phone.ui.messages.ThreadListItemUi
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * The Messages list is newest first and keyed, so a conversation that becomes
 * newest must not end up above the visible area (same fault as Recents #837).
 */
class MessagesListScrollTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val listState = LazyListState()
    private val threads = mutableStateOf(List(60) { thread("Person $it") })
    private val onMessages = mutableStateOf(true)

    private fun thread(title: String) = ThreadListItemUi(
        threadKey = "acc-1|$title",
        accountId = "acc-1",
        remoteAddress = title,
        remoteDisplayName = title,
        title = title,
        preview = "preview",
        initial = "P",
        unreadCount = 0,
        timestampMs = 1_000L,
        accountLabel = "SIP",
        registrationKind = RegistrationKind.REGISTERED,
    )

    private fun show(scrollTo: Int = 0) {
        composeRule.setContent {
            val previousNewestKey = remember { mutableStateOf<String?>(null) }
            MaterialTheme {
                if (onMessages.value) {
                    ThreadList(
                        items = threads.value,
                        listState = listState,
                        previousNewestKey = previousNewestKey,
                        hasEnabledSip = true,
                        onOpen = { _, _ -> },
                        onDeleteConversation = {},
                        onComposeNew = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        if (scrollTo > 0) {
            // On the UI thread: scrolling from the test thread can collide with a measure pass.
            composeRule.runOnIdle { listState.requestScrollToItem(scrollTo) }
            composeRule.waitForIdle()
            assertEquals("setup", scrollTo, listState.firstVisibleItemIndex)
        }
    }

    private fun change(block: () -> Unit) {
        composeRule.runOnIdle(block)
        composeRule.waitForIdle()
    }

    private fun insertNew(title: String = "New Person") = change {
        threads.value = listOf(thread(title)) + threads.value
    }

    private fun moveToTop(title: String) = change {
        val (moved, rest) = threads.value.partition { it.title == title }
        threads.value = moved + rest
    }

    private fun assertTopShows(title: String) {
        composeRule.onNodeWithText(title).assertIsDisplayed()
        assertEquals(0, listState.firstVisibleItemIndex)
    }

    @Test
    fun atTop_newThreadInserted_isVisible() {
        show()
        insertNew()
        assertTopShows("New Person")
    }

    @Test
    fun atTop_existingThreadMovedToTop_isVisible() {
        show()
        moveToTop("Person 12")
        assertTopShows("Person 12")
    }

    /** SIP threads first, SIM threads a moment later, then a reorder. */
    @Test
    fun atTop_threadsArriveInStages_newestIsVisible() {
        show()
        insertNew("Stage One")
        insertNew("Stage Two")
        moveToTop("Person 3")
        assertTopShows("Person 3")
    }

    @Test
    fun atTop_threadMovesWhileListNotShown_isVisibleOnReturn() {
        show()
        change { onMessages.value = false }
        moveToTop("Person 12")
        change { onMessages.value = true }
        assertTopShows("Person 12")
    }

    @Test
    fun scrolledDown_newThreadInserted_keepsPosition() {
        show(scrollTo = 10)
        insertNew()
        composeRule.onNodeWithText("Person 10").assertIsDisplayed()
        val visible = listState.layoutInfo.visibleItemsInfo.map { "${it.index}:${it.key}@${it.offset}" }
        assertEquals("visible $visible", 11, listState.firstVisibleItemIndex)
    }

    @Test
    fun scrolledDown_threadMovedToTop_keepsPosition() {
        show(scrollTo = 10)
        moveToTop("Person 18")
        composeRule.onNodeWithText("Person 10").assertIsDisplayed()
        val visible = listState.layoutInfo.visibleItemsInfo.map { "${it.index}:${it.key}@${it.offset}" }
        assertEquals("visible $visible", 11, listState.firstVisibleItemIndex)
    }
}
