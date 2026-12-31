package org.evensteven.phone.ui.settings

import org.evensteven.phone.R
import org.evensteven.phone.ui.seam.SeamRestoreSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPasswordSummaryTest {
    @Test
    fun noPasswordCopyAppearsOnlyWhenRestoredLinesLackPasswords() {
        assertTrue(shouldWarnMissingLinePasswords(lines = 2, linePasswordsInFile = false))
        assertFalse("passwords present but deliberately not selected must not look absent", shouldWarnMissingLinePasswords(2, true))
        assertFalse("no lines restored", shouldWarnMissingLinePasswords(null, false))
        assertFalse("empty line part", shouldWarnMissingLinePasswords(0, false))
    }

    @Test
    fun tailscaleCopyRequiresSettingsToHaveActuallyBeenRestored() {
        val skipped = SeamRestoreSummary(
            tailscaleSettings = false, tailscaleSignIn = true, credentialsIncluded = true,
            tailscaleNodeStateIncluded = true,
        )
        assertEquals(null, tailscaleRestoreMessage(skipped))
        assertEquals(
            R.string.restore_done_tailscale_signin,
            tailscaleRestoreMessage(skipped.copy(tailscaleSettings = true, tailscaleNodeStateIncluded = false)),
        )
        assertEquals(
            R.string.restore_done_tailscale_same_device,
            tailscaleRestoreMessage(skipped.copy(tailscaleSettings = true)),
        )
        assertEquals(
            R.string.restore_done_tailscale_settings,
            tailscaleRestoreMessage(skipped.copy(tailscaleSettings = true, tailscaleSignIn = false, tailscaleNodeStateIncluded = false)),
        )
    }
}
