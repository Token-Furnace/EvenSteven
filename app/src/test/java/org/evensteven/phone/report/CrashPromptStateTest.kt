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
        record(System.currentTimeMillis())
    }

    private fun record(atMs: Long) {
        CrashPromptState.bind(folder.root)
        CrashCapture.writeRecordFile(
            folder.root,
            CrashRecord("1.2.0", 1, 35, "IllegalStateException", "java.lang", emptyList(), atMs, 1),
        )
        CrashCapture.writePendingFile(folder.root, true)
    }

    @Test
    fun promptSurvivesASecondStartOfTheActivity() {
        crashed()
        CrashPromptState.onForeground()
        CrashPromptState.onForeground() // the phone was turned
        assertTrue(CrashPromptState.pending.value)
    }

    @Test
    fun anAnsweredPromptDoesNotComeBack() {
        crashed()
        CrashPromptState.onForeground()
        CrashPromptState.discard()
        CrashPromptState.onForeground()
        assertFalse(CrashPromptState.pending.value)
    }

    @Test
    fun anUnansweredPromptSurvivesTheEndOfTheProcess() {
        crashed()
        CrashPromptState.onForeground()
        assertTrue(CrashCapture.readPending(folder.root))
    }

    @Test
    fun aRecordOlderThanAWeekIsDeletedWithoutAPrompt() {
        record(System.currentTimeMillis() - 8L * 24 * 60 * 60 * 1000)
        CrashPromptState.onForeground()
        assertFalse(CrashPromptState.pending.value)
        assertTrue(CrashCapture.readLastRecord(folder.root) == null)
    }
}
