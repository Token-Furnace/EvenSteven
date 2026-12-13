package org.evensteven.phone.ui.dialpad

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.junit.Rule
import org.junit.Test

/** Compose semantics checks for the dialpad: keys, hidden backspace, narrow/large font. */
class DialpadSheetA11yTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(initial: String = "", largeFont: Boolean = false) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides if (largeFont) Density(density.density, fontScale = 2f) else density
            ) {
                Box(Modifier.width(320.dp)) {
                    DialpadSheet(
                        initialNumber = initial,
                        lines = AvailableLinesSnapshot(emptyList(), emptyList()),
                        selectedLineId = null,
                        forceEmergencyViaSim = false,
                        emergencyDetector = EmergencyNumberDetector { false },
                        contacts = emptyList(),
                        onSelectLine = {},
                        onCall = { _, _, _, _ -> },
                        onDismiss = {}
                    )
                }
            }
        }
    }

    @Test
    fun keypad_keys_expose_click_actions_at_narrow_large_font() {
        show(largeFont = true)
        for (key in listOf("1", "5", "9", "0", "*", "#")) {
            compose.onNodeWithText(key).assertHasClickAction()
        }
    }

    @Test
    fun backspace_is_not_exposed_when_the_number_is_empty() {
        show()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.backspace))
            .assertDoesNotExist()
    }

    @Test
    fun backspace_is_exposed_when_a_number_exists() {
        show(initial = "5")
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.backspace))
            .assertHasClickAction()
    }

    @Test
    fun typing_a_digit_reveals_backspace() {
        show()
        compose.onNodeWithText("5").performClick()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.backspace))
            .assertHasClickAction()
    }
}
