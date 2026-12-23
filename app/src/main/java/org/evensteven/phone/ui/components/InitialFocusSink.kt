package org.evensteven.phone.ui.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.unit.dp

/**
 * #1012: when a window opens outside touch mode (after any key input: D-pad,
 * hardware keyboard, adb keyevent), Android gives focus to the first focusable
 * node. Without this that is the search field, and the keyboard opens over the
 * tab bar. Put this before the search field: it takes that initial focus, has no
 * semantics (nothing for TalkBack to read), and Tab / D-pad move on from it to
 * the search field as usual. It must not be zero-sized: the focus search that
 * Android starts skips empty rectangles.
 */
@Composable
fun InitialFocusSink() {
    Spacer(Modifier.fillMaxWidth().height(1.dp).focusTarget())
}
