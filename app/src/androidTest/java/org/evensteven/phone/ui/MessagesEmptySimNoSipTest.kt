package org.evensteven.phone.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.messages.MessagesTab
import org.evensteven.phone.ui.messages.ThreadList
import org.junit.Rule
import org.junit.Test

/** #1572: a SIM user with no SIP line online is never shown the SIP empty sentences. */
class MessagesEmptySimNoSipTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun offlineSipAccount() = SipAccount(
        id = "acc-1",
        displayName = "Office",
        username = "alice",
        password = "secret",
        domain = "pbx.local",
        enabled = true,
    )

    @Test
    fun simEmptyShowsNeitherSipSentence() {
        composeRule.setContent {
            MaterialTheme {
                ThreadList(
                    items = emptyList(),
                    listState = LazyListState(),
                    previousNewestKey = remember { mutableStateOf<String?>(null) },
                    hasEnabledSip = false,
                    simEmpty = true,
                    onOpen = { _, _ -> },
                    onDeleteConversation = {},
                    onComposeNew = {},
                )
            }
        }
        composeRule.onNodeWithText("No SIP messages yet").assertDoesNotExist()
        composeRule.onNodeWithText("Enable and register a SIP account in Settings to send or receive SIP messages").assertDoesNotExist()
        composeRule.onNodeWithText("Send a SIP MESSAGE to any SIP URI or extension on your PBX").assertDoesNotExist()
        composeRule.onNodeWithText("New SIP Message").assertDoesNotExist()
        composeRule.onNodeWithText("New message").assertIsDisplayed()
    }

    @Test
    fun sipEmptyStillShowsSipSentencesForSipOnlyDevice() {
        composeRule.setContent {
            MaterialTheme {
                ThreadList(
                    items = emptyList(),
                    listState = LazyListState(),
                    previousNewestKey = remember { mutableStateOf<String?>(null) },
                    hasEnabledSip = true,
                    simEmpty = false,
                    onOpen = { _, _ -> },
                    onDeleteConversation = {},
                    onComposeNew = {},
                )
            }
        }
        composeRule.onNodeWithText("No SIP messages yet").assertIsDisplayed()
    }

    @Test
    fun messagesTabWiresSimEmptyForSimUserWithoutSipLine() {
        composeRule.setContent {
            MaterialTheme {
                MessagesTab(
                    conversations = emptyList(),
                    listState = LazyListState(),
                    previousNewestKey = remember { mutableStateOf<String?>(null) },
                    sipAccounts = listOf(offlineSipAccount()),
                    sipStatuses = mapOf("acc-1" to org.evensteven.phone.model.AccountStatus("acc-1", org.evensteven.phone.model.RegistrationState.UNREGISTERED)),
                    simLinesAvailable = true,
                    onOpenConversation = {},
                    onDeleteConversation = {},
                    onComposeNew = {},
                )
            }
        }
        composeRule.onNodeWithText("No SIP messages yet").assertDoesNotExist()
        composeRule.onNodeWithText("Enable and register a SIP account in Settings to send or receive SIP messages").assertDoesNotExist()
        composeRule.onNodeWithText("New message").assertIsDisplayed()
    }
}
