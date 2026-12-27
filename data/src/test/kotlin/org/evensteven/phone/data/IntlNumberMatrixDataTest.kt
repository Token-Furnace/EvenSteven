package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Test

/** Per-country cells over testdata/intl-numbers.tsv; see testdata/README.md. */
class IntlNumberMatrixDataTest {
    private fun rows(): List<List<String>> = read("intl-numbers.tsv").drop(1).map { it.split('\t') }

    private fun read(name: String): List<String> =
        javaClass.classLoader!!.getResource(name)!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }

    /** Fails on a new failing cell and on a listed cell that now passes. INTL_STRICT=1 fails on any. */
    private fun verdict(cells: Map<String, Boolean>) {
        val failing = cells.filterValues { !it }.keys.sorted()
        println("INTL data: ${cells.size} cells, ${failing.size} failing")
        failing.forEach { println("INTL-FAIL data $it") }
        val expected = if (System.getenv("INTL_STRICT") == "1") emptyList() else read("known-data.txt").sorted()
        assertEquals(expected.joinToString("\n"), failing.joinToString("\n"))
    }

    private fun sms(id: Long, address: String) = CarrierSmsHistoryMapper.CarrierSmsRow(id, 1, address, "x", id, 1, true)

    private fun named(contact: String, caller: String): Boolean {
        val record = UnifiedCallRecord(
            uniqueKey = "k", transportType = CallTransportType.CELLULAR, lineId = null, lineLabel = "SIM",
            remoteNumber = caller, remoteName = caller, nameSource = CallerNameSource.NUMBER,
            direction = CallDirection.INCOMING, timestampMs = 1L, durationSec = 0L,
        )
        val lookup = buildContactNameLookup(sequenceOf(contact to "X"))
        return applyContactName(record, lookup).nameSource == CallerNameSource.CONTACT
    }

    @Test fun countries() = verdict(buildMap {
        for (r in rows()) {
            val iso = r[0]; val national = r[2]; val e164 = r[3]
            put("$iso one-text-thread", CarrierSmsHistoryMapper.mapHistory(listOf(sms(1, national), sms(2, e164))).first.size == 1)
            put("$iso name-national-contact", named(national, e164))
            put("$iso name-national-caller", named(e164, national))
        }
        // Different countries, same last nine digits: no borrowed name.
        put("CROSS no-borrowed-name", !named("+447700900123", "+337700900123"))
    })
}
