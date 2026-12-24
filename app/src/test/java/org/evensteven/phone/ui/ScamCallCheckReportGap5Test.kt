package org.evensteven.phone.ui

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.ui.messages.MessageItemUi
import org.evensteven.phone.ui.messages.MessageStatusKind
import org.evensteven.phone.ui.messages.scamCallCheckReportDigits as messageReportDigits
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ES-PEI23 review #1180 gap5 repair pins: NEVER REPORT for emergency and
 * local-core records and messages. Choice per class (review text): emergency
 * digits and local cores - known classified (CL 133/131, CO 123) or unknown
 * locale core-shaped fail-safe - are never offered the manual report, with
 * lookup consent ON and OFF alike (the manual report is consent-independent
 * user-initiated; the disabled class holds either way). Saved/allowed records
 * stay offerable: manual user-initiated action, unchanged. Made-up 555
 * numbers only; emergency cores appear only as classification values.
 */
class ScamCallCheckReportGap5Test {

    private fun record(remoteNumber: String = "+12015550123") = UnifiedCallRecord(
        uniqueKey = "gap5",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM",
        remoteNumber = remoteNumber,
        remoteName = "",
        direction = CallDirection.INCOMING,
        timestampMs = 0L,
        durationSec = 0L,
    )

    private fun message(remoteAddress: String = "+15552671000") = MessageItemUi(
        stableKey = "k1",
        id = "id1",
        accountId = "a",
        remoteAddress = remoteAddress,
        body = "hello",
        isOutgoing = false,
        status = MessageStatusKind.RECEIVED,
        errorDetail = "",
        timestampMs = 0L,
    )

    @Test
    fun `emergency cores never reported consent on and off`() {
        for (home in listOf("US", null)) {
            for (emergency in listOf("911", "112", "999", "000", "0911", "1911")) {
                assertNull(
                    "emergency $emergency home=$home must never be reported",
                    scamCallCheckReportDigits(record(emergency), home),
                )
                assertNull(
                    "emergency message $emergency home=$home must never be reported",
                    messageReportDigits(message(emergency), home),
                )
            }
        }
    }

    @Test
    fun `known local cores never reported`() {
        val cases: List<Pair<String, String?>> = listOf(
            Pair("133", "CL"), Pair("131", "CL"), Pair("0133", "CL"), Pair("56133", "CL"),
            Pair("123", "CO"), Pair("57123", "CO"), Pair("57123", null),
        )
        for ((number, home) in cases) {
            assertNull("local core $number home=$home must never be reported", scamCallCheckReportDigits(record(number), home))
            assertNull("local core message $number home=$home must never be reported", messageReportDigits(message(number), home))
        }
    }

    @Test
    fun `unknown locale core-shaped digits fail-safe never reported`() {
        val failSafe: List<Pair<String, String?>> = listOf(Pair("190", "BR"), Pair("190", null), Pair("111", "NZ"))
        for ((number, home) in failSafe) {
            assertNull("fail-safe $number home=$home must never be reported", scamCallCheckReportDigits(record(number), home))
            assertNull("fail-safe message $number home=$home must never be reported", messageReportDigits(message(number), home))
        }
    }

    @Test
    fun `longer numbers starting with a local core stay eligible`() {
        // Nothing longer that merely starts with a core matches: ordinary
        // made-up numbers keep the manual report offerable.
        org.junit.Assert.assertEquals(
            "19115550142",
            scamCallCheckReportDigits(record("+19115550142"), "US"),
        )
    }
}
