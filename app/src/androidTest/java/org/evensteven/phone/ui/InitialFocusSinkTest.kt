package org.evensteven.phone.ui

import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.ui.components.InitialFocusSink
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** #1012: a window opened outside touch mode must not focus the search field. */
@RunWith(AndroidJUnit4::class)
class InitialFocusSinkTest {

    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun leaveTouchMode() = instrumentation.setInTouchMode(false)

    @After
    fun restoreTouchMode() = instrumentation.setInTouchMode(true)

    private lateinit var root: View

    private fun openWindow(withSink: Boolean) {
        compose.setContent {
            root = LocalView.current
            Column {
                if (withSink) InitialFocusSink()
                BasicTextField(value = "x", onValueChange = {}, modifier = Modifier.testTag("search"))
            }
        }
        // What ViewRootImpl does for a new window outside touch mode.
        compose.runOnIdle { root.requestFocus(View.FOCUS_DOWN) }
        compose.waitForIdle()
    }

    /** Control: proves this harness reproduces the bug. */
    @Test
    fun withoutSinkTheSearchFieldTakesInitialFocus() {
        openWindow(withSink = false)
        compose.onNodeWithTag("search").assertIsFocused()
    }

    @Test
    fun searchFieldIsNotFocusedAtStartAndTapStillFocusesIt() {
        openWindow(withSink = true)
        compose.onNodeWithTag("search").assertIsNotFocused()
        compose.onNodeWithTag("search").performClick()
        compose.onNodeWithTag("search").assertIsFocused()
    }
}
