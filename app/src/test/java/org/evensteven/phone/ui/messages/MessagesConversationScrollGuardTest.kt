package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1118 source guard for the conversation scroll wiring: the composables
 * need a Compose/Android runtime, so the behavioral list-host cases live in
 * androidTest (MessagesConversationScrollTest) while this pins that production
 * consults the pure decision and scrolls only on decision-true paths (the
 * 500 ms picture settle included), never on delete/same-size updates.
 */
class MessagesConversationScrollGuardTest {
    private fun source(path: String): String = listOf(
        File(path),
        File("app/$path")
    ).first { it.exists() }.readText()

    private val tabSource: String =
        source("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt")

    @Test
    fun sheetWiresTheExtractedScrollWithTheThreadKey() {
        assertTrue(
            "MessageThreadSheet must delegate to the extracted scroll composable",
            tabSource.contains("ConversationScrollToBottom(")
        )
        val call = tabSource.substringAfter("ConversationScrollToBottom(")
            .substringBefore("\n    )")
        assertTrue("items passed", call.contains("items = messageItems"))
        assertTrue("listState passed", call.contains("listState = listState"))
        assertTrue("threadKey passed", call.contains("threadKey = conversation.threadKey"))
    }

    @Test
    fun scrollHappensOnlyInsideTheDecisionTrueBranch() {
        val decisionBranch = tabSource.indexOf("if (shouldScrollToBottom) {")
        assertTrue("decision-true branch must exist", decisionBranch >= 0)
        assertTrue(
            "animateScrollToItem must sit inside the decision-true branch",
            tabSource.indexOf("animateScrollToItem") > decisionBranch
        )
        assertTrue(
            "the 500 ms picture settle must sit inside the decision-true branch",
            tabSource.indexOf("delay(500)") > decisionBranch
        )
        assertTrue(
            "the settle scrollToItem must sit inside the decision-true branch",
            tabSource.indexOf("scrollToItem(items.lastIndex") > decisionBranch
        )
        assertEquals(
            "exactly one animateScrollToItem in MessagesTab.kt",
            1,
            tabSource.split("animateScrollToItem").size - 1
        )
        assertEquals(
            "exactly one 500 ms picture settle",
            1,
            tabSource.split("delay(500)").size - 1
        )
    }

    @Test
    fun decisionConsultsPreInsertAtBottomAndOwnOutgoing() {
        assertTrue(
            "wasAtBottom read before layout (canScrollForward false = at end)",
            tabSource.contains("wasAtBottom = !listState.canScrollForward")
        )
        assertTrue(
            "own outgoing read from the real model field MessageItemUi.isOutgoing",
            tabSource.contains("lastItemIsOwn = items.lastOrNull()?.isOutgoing == true")
        )
        assertTrue(
            "previous size tracked in state",
            tabSource.contains("previousSize = previousMessageSize.value")
        )
        assertTrue(
            "decision keyed on the item count",
            tabSource.contains("newSize = items.size")
        )
    }

    @Test
    fun previousSizeResetsPerThread() {
        assertTrue(
            "previous size must reset when the thread changes",
            tabSource.contains("remember(threadKey) { mutableStateOf<Int?>(null) }")
        )
    }
}
