package org.evensteven.phone.data

import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #49: sip_call_logs.account_label is a call-time snapshot. Renaming a
 * SIP account must not rewrite history; only legacy rows without a snapshot
 * may fall back to the current account label.
 */
class SipHistoryLineLabelTest {

    private fun account(displayName: String) = SipAccount(
        displayName = displayName,
        username = "user",
        password = "secret",
        domain = "pbx.example"
    )

    @Test
    fun historicalSnapshotSurvivesAccountRename() {
        val historicalRow = "Lab6012"
        val renamed = account("EDITEDTEST")
        assertEquals("EDITEDTEST", renamed.effectiveLabel)

        var liveLookups = 0
        val shown = SipHistoryLineLabel.resolve(historicalRow) {
            liveLookups++
            renamed.effectiveLabel
        }

        assertEquals("Lab6012", shown)
        // The snapshot wins without even consulting the current account table.
        assertEquals(0, liveLookups)
    }

    @Test
    fun newRowAfterRenameKeepsRenamedLabelAfterRestore() {
        // addSipCallRecord stores the label it is given; the coordinator
        // passes the live account's effectiveLabel at call time.
        val snapshotWrittenAfterRename = account("EDITEDTEST").effectiveLabel
        assertEquals("EDITEDTEST", snapshotWrittenAfterRename)

        val restored = account("Lab6012")
        assertEquals("Lab6012", restored.effectiveLabel)
        assertEquals(
            "EDITEDTEST",
            SipHistoryLineLabel.resolve(snapshotWrittenAfterRename) { restored.effectiveLabel }
        )
    }

    @Test
    fun legacyBlankSnapshotFallsBackToCurrentAccountLabel() {
        val current = account("Lab6012")
        assertEquals("Lab6012", SipHistoryLineLabel.resolve(null) { current.effectiveLabel })
        assertEquals("Lab6012", SipHistoryLineLabel.resolve("") { current.effectiveLabel })
        assertEquals("Lab6012", SipHistoryLineLabel.resolve("   ") { current.effectiveLabel })
    }

    @Test
    fun legacyRowWithoutAccountOrLabelFallsBackToSip() {
        assertEquals("SIP", SipHistoryLineLabel.resolve(null) { null })
        assertEquals("SIP", SipHistoryLineLabel.resolve("") { "  " })
    }

    @Test
    fun deletedAccountStillKeepsStoredSnapshot() {
        assertEquals("PBX One", SipHistoryLineLabel.resolve("PBX One") { null })
    }
}
