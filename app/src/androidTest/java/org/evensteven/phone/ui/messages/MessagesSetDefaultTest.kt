package org.evensteven.phone.ui.messages

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.evensteven.phone.ui.RoleRefusedCard
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MessagesSetDefaultTest {
    @get:Rule val compose = createComposeRule()

    /** #1689: with large text the two text buttons used up the row and Close was gone. */
    @Test fun refusalCardKeepsCloseWithLargeText() {
        var closed = 0
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                    androidx.compose.foundation.layout.Box(Modifier.width(330.dp)) {
                        RoleRefusedCard(LocalContext.current, "RESULT_CANCELED (0)", onDismiss = { closed++ })
                    }
                }
            }
        }
        for (tag in listOf("role_refused_more_info_button", "role_refused_app_info_button", "role_refused_dismiss_button")) {
            compose.onNodeWithTag(tag).assertIsDisplayed()
        }
        compose.onNodeWithTag("role_refused_dismiss_button").performClick()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test fun buttonIsAvailableOnlyForTheNotDefaultCardAndBanner() {
        val item = ThreadListItemUi(
            threadKey = "sample", accountId = "sip", remoteAddress = "sample@example.invalid",
            remoteDisplayName = "Example", title = "Example", preview = "A made-up message",
            initial = "E", unreadCount = 0, timestampMs = 1000, accountLabel = "SIP",
            registrationKind = RegistrationKind.REGISTERED,
        )
        val items = mutableStateOf(emptyList<ThreadListItemUi>())
        val state = mutableStateOf<CarrierListState?>(null)
        val loading = mutableStateOf(false)
        val refused = mutableStateOf(false)
        var requests = 0
        compose.setContent {
            MaterialTheme {
                ThreadList(
                    items = items.value, listState = rememberLazyListState(),
                    previousNewestKey = remember { mutableStateOf(null) },
                    onOpen = { _, _ -> }, onDeleteConversation = {}, onComposeNew = {},
                    carrierState = state.value, carrierLoading = loading.value,
                    carrierReadCompleted = !loading.value, onRequestSmsRole = { requests++ },
                    roleRefusedCard = if (refused.value) { { Text("Refused") } } else null,
                )
            }
        }
        val button = compose.onNodeWithTag("messages_set_default")
        for (rows in listOf(emptyList(), listOf(item))) {
            compose.runOnIdle { items.value = rows; state.value = null }
            button.assertDoesNotExist()
            compose.runOnIdle { loading.value = true }
            button.assertDoesNotExist()
            compose.runOnIdle { loading.value = false; state.value = CarrierListState.Failed("Example failure") }
            button.assertDoesNotExist()
            compose.runOnIdle { state.value = CarrierListState.NotDefault("Other app") }
            button.assertHasClickAction().performClick()
            compose.onNodeWithText("Refused").assertDoesNotExist()
            compose.runOnIdle { refused.value = true }
            compose.onNodeWithText("Refused").assertIsDisplayed()
            button.assertHasClickAction() // the card says "Then tap Set default again"
            compose.runOnIdle { refused.value = false }
        }
        compose.runOnIdle { assertEquals(2, requests) }
    }
}
