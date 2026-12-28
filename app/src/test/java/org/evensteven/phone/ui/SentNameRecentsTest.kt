package org.evensteven.phone.ui

import org.evensteven.phone.data.SipCallLogRow
import org.evensteven.phone.data.SystemCallLogMapper
import org.evensteven.phone.data.applyContactName
import org.evensteven.phone.data.applySentNameRule
import org.evensteven.phone.model.CallerNameSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #1489: Recents keeps the caller's sent name apart from the title. */
class SentNameRecentsTest {
    private val address = "sip:5550100@pbx.example"

    private fun row(name: String, direction: String = "INCOMING", source: CallerNameSource = CallerNameSource.SIP_FROM) =
        SystemCallLogMapper.mapSipRow(
            SipCallLogRow(
                id = 1, remoteNumber = address, remoteName = name, accountId = "a",
                storedDirection = direction, timestampMs = 1, durationSec = 0, nameSource = source,
            ),
            lineLabel = "Work",
        )

    @Test
    fun unsavedCallerIsTitledByAddressWithTheSentNameKept() {
        val shown = applySentNameRule(row("Pat Example"))
        assertEquals(address, shown.remoteName)
        assertEquals("Pat Example", recentSentName(shown))
    }

    @Test
    fun savedCallerKeepsBothNames() {
        val shown = applySentNameRule(applyContactName(row("Pat Example"), mapOf("5550100@pbx.example" to "Aunt Pat")))
        assertEquals("Aunt Pat", shown.remoteName)
        assertEquals("Pat Example", recentSentName(shown))
    }

    @Test
    fun aSentNameThatSaysTheSameIsNotRepeated() {
        val saved = applyContactName(row("aunt pat"), mapOf("5550100@pbx.example" to "Aunt Pat"))
        assertNull(recentSentName(saved))
        assertNull(recentSentName(applySentNameRule(row("5550100"))))
    }

    @Test
    fun aDialledRowsStoredNameIsNotACallerIdName() {
        val shown = applySentNameRule(row("Pat", "OUTGOING", CallerNameSource.UNKNOWN))
        assertNull(shown.sentName)
        assertEquals(address, shown.remoteName)
    }

    @Test
    fun olderIncomingRowsWithoutANameSourceStillCountAsSent() {
        assertEquals("Pat", row("Pat", "MISSED", CallerNameSource.UNKNOWN).sentName)
    }

    @Test
    fun withoutContactsTheRowStaysAsBeforeAndIsNotLabelledTwice() {
        assertNull(recentSentName(row("Pat Example")))
    }
}
