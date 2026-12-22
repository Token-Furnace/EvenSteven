package org.evensteven.phone.ui

import org.evensteven.phone.R
import org.evensteven.phone.ui.components.strictRouteErrorDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Issue #27 display slice: the strict-route error dialog's title/message model
 * ([strictRouteErrorDisplay]) and the message resources it can display.
 *
 * The RouteError -> string mapping itself lives in
 * UnifiedCallCoordinator.formatRouteError (bound to an Android Context, so not
 * JVM-testable here); this test pins the dialog contract (title + dismiss
 * action + exact message) for the unavailable-line text and proves every
 * RouteError variant has a well-formed English message resource.
 */
class StrictRouteErrorDisplayTest {

    private val placeholderRegex = Regex("""%(\d+)\$([sd])""")

    private fun englishStrings(): Map<String, String> {
        val candidates = listOf(File("src/main/res"), File("app/src/main/res"))
        val resDir = candidates.firstOrNull { it.isDirectory } ?: candidates.first()
        val file = File(resDir, "values/strings.xml")
        assertTrue("missing $file", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>(nodes.length)
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i)
            map[elem.attributes.getNamedItem("name").nodeValue] = elem.textContent
        }
        return map
    }

    private fun placeholders(value: String): List<Pair<Int, String>> =
        placeholderRegex.findAll(value)
            .map { it.groupValues[1].toInt() to it.groupValues[2] }
            .toList()

    @Test
    fun unavailableLineMessage_usesStrictRoutingTitle_exactMessage_andCloseAction() {
        val handle = "sim_sub_1"
        val template = englishStrings().getValue("route_err_sim_unavailable")
        val message = String.format(template, handle)

        val display = strictRouteErrorDisplay(message)

        assertEquals(R.string.route_error_title, display.titleRes)
        assertEquals(R.string.close, display.confirmRes)
        // The dialog must show the coordinator's message verbatim (no truncation/rewording).
        assertEquals(message, display.message)
        assertTrue("message must name the vanished line: $message", message.contains(handle))
        assertTrue(
            "message must state no silent line switching: $message",
            message.contains("instead of switching")
        )
    }

    @Test
    fun bluetoothRefusalDisplay_usesNeutralTitle_andBtStringsExist() {
        // #856: Bluetooth refusals carry their own neutral title, never the
        // strict-routing "Call blocked" title; the default stays strict.
        val display = strictRouteErrorDisplay("msg", R.string.route_error_title_bluetooth)
        assertEquals(R.string.route_error_title_bluetooth, display.titleRes)
        assertEquals(R.string.route_error_title, strictRouteErrorDisplay("msg").titleRes)

        val strings = englishStrings()
        val title = strings.getValue("route_error_title_bluetooth")
        assertTrue(!title.isNullOrBlank())
        assertNotEquals(title, strings.getValue("route_error_title"))
        val notConnected = strings.getValue("route_err_bluetooth_not_connected")
        assertEquals(
            listOf(1),
            placeholders(notConnected!!).map { it.first }
        )
    }

    @Test
    fun unavailableLineTitle_isPresentAndDistinctFromMessage() {
        val strings = englishStrings()
        val title = strings.getValue("route_error_title")
        val message = strings.getValue("route_err_sim_unavailable")
        assertTrue(title.isNotBlank())
        assertNotEquals(title, message)
    }

    @Test
    fun everyRouteErrorKind_hasAMessageResourceWithExpectedPlaceholders() {
        // Mirrors UnifiedCallCoordinator.formatRouteError's when-branches.
        val expected = mapOf(
            "route_err_empty_number" to emptyList(),
            "route_err_no_line" to emptyList(),
            "route_err_invalid_number_for_sim" to listOf(1),
            "route_err_sim_unavailable" to listOf(1),
            "route_err_sip_missing" to emptyList(),
            "route_err_sip_disabled" to listOf(1),
            "route_err_sip_offline" to listOf(1, 2),
            "route_err_invalid_sip_target" to listOf(1)
        )
        val strings = englishStrings()
        for ((key, positions) in expected) {
            val value = strings[key]
            assertTrue("missing string resource $key", value != null && value.isNotBlank())
            assertEquals(
                "placeholder positions in $key",
                positions,
                placeholders(value!!).map { it.first }
            )
        }
    }
}
