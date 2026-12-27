package org.evensteven.phone.routing

import org.junit.Assert.assertEquals
import org.junit.Test

/** Per-country cells over testdata/intl-numbers.tsv; see testdata/README.md. */
class IntlNumberMatrixEmergencyTest {
    private fun rows(): List<List<String>> = read("intl-numbers.tsv").drop(1).map { it.split('\t') }

    private fun read(name: String): List<String> =
        javaClass.classLoader!!.getResource(name)!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }

    /** Fails on a new failing cell and on a listed cell that now passes. INTL_STRICT=1 fails on any. */
    private fun verdict(cells: Map<String, Boolean>) {
        val failing = cells.filterValues { !it }.keys.sorted()
        println("INTL emergency: ${cells.size} cells, ${failing.size} failing")
        failing.forEach { println("INTL-FAIL emergency $it") }
        val expected = if (System.getenv("INTL_STRICT") == "1") emptyList() else read("known-emergency.txt").sorted()
        assertEquals(expected.joinToString("\n"), failing.joinToString("\n"))
    }

    // Backup list only (used when Android cannot answer). Never dials anything.
    @Test fun countries() = verdict(buildMap {
        for (r in rows()) {
            put("${r[0]} emergency-backup-list",
                r[7].split(';').all { it in AndroidEmergencyDetector.WELL_KNOWN_EMERGENCY_NUMBERS })
        }
    })
}
