package org.evensteven.phone.routing

import org.junit.Assert.assertEquals
import org.junit.Test

/** Per-country cells over testdata/intl-numbers.tsv; see testdata/README.md. */
class IntlNumberMatrixRoutingTest {
    private fun rows(): List<List<String>> = read("intl-numbers.tsv").drop(1).map { it.split('\t') }

    private fun read(name: String): List<String> =
        javaClass.classLoader!!.getResource(name)!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }

    /** Fails on a new failing cell and on a listed cell that now passes. INTL_STRICT=1 fails on any. */
    private fun verdict(cells: Map<String, Boolean>) {
        val failing = cells.filterValues { !it }.keys.sorted()
        println("INTL routing: ${cells.size} cells, ${failing.size} failing")
        failing.forEach { println("INTL-FAIL routing $it") }
        val expected = if (System.getenv("INTL_STRICT") == "1") emptyList() else read("known-routing.txt").sorted()
        assertEquals(expected.joinToString("\n"), failing.joinToString("\n"))
    }

    @Test fun countries() = verdict(buildMap {
        // "+CC (0)..." as printed on letterheads: the trunk 0 must not be dialled.
        for (r in rows().filter { it[5] == "0" && it[0] != "IT" }) {
            val national = r[2].filter(Char::isDigit)
            if (!national.startsWith("0")) continue
            val rest = national.drop(1)
            val digits = r[3].removePrefix("+")
            if (!digits.endsWith(rest)) continue
            val typed = "+${digits.removeSuffix(rest)} (0)$rest"
            val dialled = SipTarget.resolve(typed, "pbx.example").toString()
            put("${r[0]} sip-trunk-zero", digits in dialled)
        }
    })
}
