package org.evensteven.phone.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #987 repair D3 pin: counts are shown only when the restore really brought them back. */
class BackupSummaryPinTest {

    private fun summary(historyFailed: Boolean) = RestoreSummary(
        lines = 1, tailscaleSettings = false, tailscaleSignIn = false, preferences = 0,
        credentialsIncluded = true, texts = 4, pictures = 3, historyFailed = historyFailed,
    )

    @Test
    fun countsAreHiddenWhenHistoryFailed() {
        val failed = summary(historyFailed = true)
        assertNull(failed.textsShown)
        assertNull(failed.picturesShown)
    }

    @Test
    fun countsAreShownOnSuccess() {
        val ok = summary(historyFailed = false)
        assertEquals(4, ok.textsShown)
        assertEquals(3, ok.picturesShown)
    }
}