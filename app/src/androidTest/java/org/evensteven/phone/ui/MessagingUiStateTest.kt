package org.evensteven.phone.ui

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.ui.messages.AccountOptionUi
import org.evensteven.phone.ui.messages.MessageThreadSheet
import org.evensteven.phone.ui.messages.NewSipMessageDialog
import org.evensteven.phone.ui.messages.RegistrationKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MessagingUiStateTest {
    @get:Rule
    val compose = createComposeRule()

    private val conversation = VoipConversation(
        threadKey = "acct|600",
        accountId = "acct",
        remoteAddress = "600",
        remoteDisplayName = "600",
        lastMessagePreview = "hi",
        lastTimestampMs = 1L,
        unreadCount = 0,
        transport = VoipMessageTransport.SIP_SIMPLE
    )

    @androidx.compose.runtime.Composable
    private fun Thread(messages: List<VoipMessage>) = MessageThreadSheet(
        conversation = conversation,
        messages = messages,
        account = null,
        accountStatus = null,
        onSend = { _, _, _, _, _ -> },
        onCallPeer = { _, _, _ -> },
        onDeleteMessage = {},
        onDeleteThread = {},
        onActiveThreadChanged = {},
        onDismiss = {}
    )

    @Test
    fun replyDraftSurvivesRecreation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Thread(emptyList()) }
        compose.onNodeWithTag("messages_composer_field").performTextInput("keep me")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("messages_composer_field").assertTextContains("keep me")
    }

    @Test
    fun newMessageFieldsSurviveRecreation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            NewSipMessageDialog(
                sipAccounts = emptyList(),
                sipStatuses = emptyMap(),
                // With no line at all the dialog shows only a hint, no fields.
                carrierOptions = listOf(AccountOptionUi("carrier:1", "SIM", RegistrationKind.REGISTERED)),
                onSend = { _, _, _, _ -> },
                onOpenThread = { _, _, _ -> },
                onDismiss = {}
            )
        }
        compose.onNodeWithTag("messages_new_target").performTextInput("600")
        compose.onNodeWithTag("messages_new_body").performTextInput("keep me")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("messages_new_target").assertTextContains("600")
        compose.onNodeWithTag("messages_new_body").assertTextContains("keep me")
    }

    @Test
    fun sendOnItsWayStaysBlockedAfterRecreationAndSettlesThere() {
        var sends = 0
        var settle: (VoipMessageSendResult) -> Boolean = { false }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            NewSipMessageDialog(
                sipAccounts = emptyList(),
                sipStatuses = emptyMap(),
                carrierOptions = listOf(AccountOptionUi("carrier:1", "SIM", RegistrationKind.REGISTERED)),
                onSend = { _, _, _, onResult ->
                    sends++
                    settle = onResult
                },
                onOpenThread = { _, _, _ -> },
                onDismiss = {}
            )
        }
        compose.onNodeWithTag("messages_new_target").performTextInput("600")
        compose.onNodeWithTag("messages_new_body").performTextInput("once")
        compose.onNodeWithTag("messages_new_send").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("messages_new_send").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(settle(VoipMessageSendResult.Failed("no service"))) }
        compose.onNodeWithTag("messages_new_send").assertIsEnabled()
        assertEquals(1, sends)
    }

    @Test
    fun longFailureReasonLeavesRetryVisible() {
        var retry = ""
        compose.setContent {
            retry = LocalContext.current.getString(R.string.retry_button)
            Thread(
                listOf(
                    VoipMessage(
                        id = "1",
                        threadKey = "acct|600",
                        accountId = "acct",
                        remoteAddress = "600",
                        remoteDisplayName = "600",
                        body = "hi",
                        direction = VoipMessageDirection.OUTGOING,
                        status = VoipMessageStatus.FAILED,
                        errorDetail = "a very long refusal reason ".repeat(12)
                    )
                )
            )
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription(retry).assertWidthIsAtLeast(20.dp)
    }
}
