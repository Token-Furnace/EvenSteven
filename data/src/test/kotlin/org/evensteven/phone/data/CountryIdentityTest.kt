package org.evensteven.phone.data

import java.io.File
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Country identity joins for contacts and carrier message history. */
class CountryIdentityTest {
    private data class Row(val iso: String, val national: String, val e164: String)
    private val rows: List<Row> by lazy {
        File("../screening-core/testdata/country-identities.tsv").readLines().drop(1).filter(String::isNotBlank).map { line ->
            val c = line.split('\t')
            require(c.size == 5) { "Expected five non-emergency columns: $line" }
            Row(c[0], c[2], c[3])
        }
    }

    private fun record(number: String) = UnifiedCallRecord(
        uniqueKey = "identity:$number", transportType = CallTransportType.CELLULAR, lineId = null,
        lineLabel = "SIM", remoteNumber = number, remoteName = number, nameSource = CallerNameSource.NUMBER,
        direction = CallDirection.INCOMING, timestampMs = 1L, durationSec = 0L,
    )

    @Test fun contactNameJoinUsesProductionLookupAndBothFormsPerCountry() {
        assertEquals("oracle rows", 37, rows.size)
        assertEquals("one row per ISO", rows.size, rows.map { it.iso }.toSet().size)
        for (r in rows) {
            if (r.iso == "AR") continue // Ambiguous mobile/fixed-line national identity remains separate.
            val lookup = buildContactNameLookup(sequenceOf(r.national to "Fixture contact"), r.iso)
            val joined = applyContactName(record(r.e164), lookup, r.iso)
            assertEquals("${r.iso} national contact lookup", "Fixture contact", joined.remoteName)
            assertEquals("${r.iso} provenance", CallerNameSource.CONTACT, joined.nameSource)
            val reverse = buildContactNameLookup(sequenceOf(r.e164 to "Fixture contact"), r.iso)
            assertEquals("${r.iso} international contact lookup", "Fixture contact", applyContactName(record(r.national), reverse, r.iso).remoteName)
            assertEquals("${r.iso} unrelated caller retains number", "+331100000001",
                applyContactName(record("+331100000001"), lookup, r.iso).remoteName)
        }
    }

    @Test fun carrierHistoryJoinsBothFormsAndKeepsCountriesSeparate() {
        for (r in rows) {
            if (r.iso == "AR") continue
            val national = CarrierSmsHistoryMapper.carrierThreadKey(7, r.national, r.iso)
            val international = CarrierSmsHistoryMapper.carrierThreadKey(7, r.e164, r.iso)
            assertEquals("${r.iso} carrier thread key", national, international)
            val mapped = CarrierSmsHistoryMapper.mapHistory(listOf(
                CarrierSmsHistoryMapper.CarrierSmsRow(1, 7, r.national, "national", 1L, 1, false),
                CarrierSmsHistoryMapper.CarrierSmsRow(2, 7, r.e164, "international", 2L, 1, false),
            ), r.iso)
            assertEquals("${r.iso} carrier rows share one thread", 1, mapped.first.size)
            assertEquals("${r.iso} both history messages retained", 2, mapped.second.values.single().size)
        }
        assertNotEquals(
            CarrierSmsHistoryMapper.carrierThreadKey(7, "+447400123456", "GB"),
            CarrierSmsHistoryMapper.carrierThreadKey(7, "+334700123456", "GB"),
        )
        // Argentina's national mobile presentation does not prove a fixed-line identity.
        assertNotEquals(canonicalFavoriteNumber("1100000001", "AR"), canonicalFavoriteNumber("+5491100000001", "AR"))
        assertNotEquals(
            CarrierSmsHistoryMapper.carrierThreadKey(7, "1100000001", "AR"),
            CarrierSmsHistoryMapper.carrierThreadKey(7, "+5491100000001", "AR"),
        )
        // India permits the mobile number with no trunk zero.
        assertEquals(canonicalFavoriteNumber("+919876543210", "IN"), canonicalFavoriteNumber("9876543210", "IN"))
    }
}
