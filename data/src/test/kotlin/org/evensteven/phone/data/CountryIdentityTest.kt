package org.evensteven.phone.data

import java.io.File
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Same synthetic cases as screening, including the AR mobile/fixed-line counterexample. */
@RunWith(Parameterized::class)
class CountryIdentityTest(
    private val iso: String,
    private val national: String,
    private val international: String,
) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0} {1}")
        fun cases(): List<Array<String>> {
            val rows = File("../screening-core/testdata/country-identities.tsv").readLines().drop(1).map { line ->
                val c = line.split('\t')
                arrayOf(c[0], c[2], c[3])
            }
            require(rows.size == 37 && rows.map { it[0] }.distinct().size == 37)
            return rows + listOf(arrayOf("IN", "98765 43210", "+919876543210"))
        }
    }

    @Test fun contactNameJoinBothWays() {
        for ((contact, caller) in listOf(national to international, international to national)) {
            val record = UnifiedCallRecord(
                uniqueKey = "row", transportType = CallTransportType.CELLULAR, lineId = null, lineLabel = "SIM",
                remoteNumber = caller, remoteName = caller, nameSource = CallerNameSource.NUMBER,
                direction = CallDirection.INCOMING, timestampMs = 1L, durationSec = 0L,
            )
            val lookup = buildContactNameLookup(sequenceOf(contact to "Fixture contact"), iso)
            val joined = applyContactName(record, lookup, iso)
            assertEquals(if (iso == "AR") caller else "Fixture contact", joined.remoteName)
            assertEquals(iso != "AR", joined.nameSource == CallerNameSource.CONTACT)
            assertEquals(caller, joined.remoteNumber)
        }
    }

    @Test fun carrierHistoryKeepsTheOriginalAddresses() {
        val addresses = listOf(national, international)
        val rows = addresses.mapIndexed { index, address ->
            CarrierSmsHistoryMapper.CarrierSmsRow(index.toLong(), 7, address, "text", 1L, 1, true)
        }
        val (threads, messages) = CarrierSmsHistoryMapper.mapHistory(rows, iso)
        assertEquals(if (iso == "AR") 2 else 1, threads.size)
        assertEquals(addresses.sorted(), messages.values.flatten().map { it.remoteAddress }.sorted())
        for (address in addresses) {
            val key = CarrierSmsHistoryMapper.carrierThreadKey(7, address, iso)
            assertEquals(if (iso == "AR") 1 else 2, messages.getValue(key).size)
        }
    }
}
