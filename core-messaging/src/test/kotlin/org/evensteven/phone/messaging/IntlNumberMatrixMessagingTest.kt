package org.evensteven.phone.messaging

import org.junit.Assert.assertEquals
import org.junit.Test

/** Per-country cells over testdata/intl-numbers.tsv; see testdata/README.md. */
class IntlNumberMatrixMessagingTest {
    private fun rows(): List<List<String>> = read("intl-numbers.tsv").drop(1).map { it.split('\t') }

    private fun read(name: String): List<String> =
        javaClass.classLoader!!.getResource(name)!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }

    /** Fails on a new failing cell and on a listed cell that now passes. INTL_STRICT=1 fails on any. */
    private fun verdict(cells: Map<String, Boolean>) {
        val failing = cells.filterValues { !it }.keys.sorted()
        println("INTL messaging: ${cells.size} cells, ${failing.size} failing")
        failing.forEach { println("INTL-FAIL messaging $it") }
        val expected = if (System.getenv("INTL_STRICT") == "1") emptyList() else read("known-messaging.txt").sorted()
        assertEquals(expected.joinToString("\n"), failing.joinToString("\n"))
    }

    @Test fun countries() = verdict(buildMap {
        val line = LineMessaging(token = true, relay = false)
        // #1457: a foreign number typed without + must not take the +1 voip.ms route.
        // The table's made-up numbers are not NANP-shaped, so add two common shapes that are.
        val shapes = listOf("IN-no-trunk" to "98765 43210", "MX-mobile" to "55 2234 5678")
        for ((name, number) in rows().filter { it[1] != "NANP" }.map { it[0] to it[2] } + shapes) {
            put("$name national-form-not-sent-as-plus1",
                ProviderSendPolicy.chooseFor(number, "hi", listOf(1000), line) != ProviderSendPolicy.Way.PROVIDER)
        }
    })
}
