package org.evensteven.phone.report

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Issue #828: the prompt appears once and stays until the user answers it. */
class CrashPromptStateTest {

    @get:Rule
    val folder = TemporaryFolder()

    @After
    fun reset() = CrashPromptState.consumed()

    private fun crashed() {
        CrashPromptState.bind(folder.root)
        CrashCapture.writePendingFile(folder.root, true)
    }

    @Test
    fun promptSurvivesASecondStartOfTheActivity() {
        crashed()
        CrashPromptState.foregroundReadOnce()
        CrashPromptState.foregroundReadOnce() // the phone was turned
        assertTrue(CrashPromptState.pending.value)
    }

    @Test
    fun anAnsweredPromptDoesNotComeBack() {
        crashed()
        CrashPromptState.foregroundReadOnce()
        CrashPromptState.discard()
        CrashPromptState.foregroundReadOnce()
        assertFalse(CrashPromptState.pending.value)
    }
}
