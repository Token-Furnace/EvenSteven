package org.evensteven.phone.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.BUILT_IN_TAILSCALE_OFFLINE_DETAIL
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.settings.SipAccountCard
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * Issue #752: a relay-required line refused with the built-in-offline
 * detail (built-in switch OFF) shows the localized "Turn on Built-in
 * Tailscale" remedy as a one-tap button; with the switch already ON
 * the raw detail stays and no action is offered. Same minimal-host
 * pattern as SipAccountCardDeleteConfirmTest (no MainActivity launch).
 */
class SipAccountCardTurnOnTailscaleTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun account() = SipAccount(
        id = "acc-relay",
        displayName = "RelayLine",
        username = "6012",
        password = "secret",
        domain = "pbx.example.com",
        useEmbeddedTailscale = true,
    )

    private fun status() = AccountStatus(
        accountId = "acc-relay",
        state = RegistrationState.UNREGISTERED,
        detail = BUILT_IN_TAILSCALE_OFFLINE_DETAIL,
    )

    @Test
    fun builtInOffShowsOneTapRemedyThatFiresOnce() {
        val turns = mutableListOf<Unit>()
        composeRule.setContent {
            MaterialTheme {
                SipAccountCard(
                    acc = account(),
                    status = status(),
                    onToggle = { _, _ -> },
                    onEditClick = {},
                    onDeleteClick = {},
                    onTurnOnBuiltInTailscale = { turns += Unit },
                    builtInTailscaleEnabled = false,
                )
            }
        }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val actionText = ctx.getString(R.string.turn_on_builtin_tailscale)
        composeRule.onNodeWithText(actionText, substring = true).assertExists()
        composeRule.onNodeWithTag("settings_sip_turn_on_builtin_tailscale").performClick()
        assertEquals(1, turns.size)
    }

    @Test
    fun builtInOnKeepsRawDetailAndOffersNoAction() {
        composeRule.setContent {
            MaterialTheme {
                SipAccountCard(
                    acc = account(),
                    status = status(),
                    onToggle = { _, _ -> },
                    onEditClick = {},
                    onDeleteClick = {},
                    onTurnOnBuiltInTailscale = { throw AssertionError("must not fire") },
                    builtInTailscaleEnabled = true,
                )
            }
        }
        // Absence must be asserted with assertDoesNotExist: fetching the
        // semantics node throws AssertionError when nothing matches.
        composeRule.onNodeWithTag("settings_sip_turn_on_builtin_tailscale").assertDoesNotExist()
        composeRule.onNodeWithText(BUILT_IN_TAILSCALE_OFFLINE_DETAIL, substring = true)
            .assertExists()
    }

    @Test
    fun disabledAccountNeverShowsAction() {
        composeRule.setContent {
            MaterialTheme {
                SipAccountCard(
                    acc = account().copy(enabled = false),
                    status = status(),
                    onToggle = { _, _ -> },
                    onEditClick = {},
                    onDeleteClick = {},
                    onTurnOnBuiltInTailscale = { throw AssertionError("must not fire") },
                    builtInTailscaleEnabled = false,
                )
            }
        }
        composeRule.onNodeWithTag("settings_sip_turn_on_builtin_tailscale")
            .assertDoesNotExist()
    }

    @Test
    fun nonExactDetailNeverShowsAction() {
        composeRule.setContent {
            MaterialTheme {
                SipAccountCard(
                    acc = account(),
                    status = AccountStatus(
                        accountId = "acc-relay",
                        state = RegistrationState.UNREGISTERED,
                        detail = "Signaling proxy unavailable",
                    ),
                    onToggle = { _, _ -> },
                    onEditClick = {},
                    onDeleteClick = {},
                    onTurnOnBuiltInTailscale = { throw AssertionError("must not fire") },
                    builtInTailscaleEnabled = false,
                )
            }
        }
        composeRule.onNodeWithTag("settings_sip_turn_on_builtin_tailscale")
            .assertDoesNotExist()
        composeRule.onNodeWithText("Signaling proxy unavailable", substring = true)
            .assertExists()
    }
}
