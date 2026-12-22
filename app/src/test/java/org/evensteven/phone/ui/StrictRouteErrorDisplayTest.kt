package org.evensteven.phone.ui

import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #750 Part A: the modal strict-route error dialog and its title string were
 * removed. The coordinator's RouteError messages still exist for inline /
 * in-call notices, so every RouteError variant keeps a well-formed English
 * message resource; the new dialpad inline strings are pinned here too.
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
    fun strictRoutingDialogTitleResource_isGone() {
        val strings = englishStrings()
        assertFalse("route_error_title must be removed", strings.containsKey("route_error_title"))
        assertFalse(
            "the old popup title must not exist anywhere in base strings",
            strings.values.any { it.contains("Call blocked (Strict routing)") }
        )
    }

    @Test
    fun inlineDialpadReasonStrings_nameTheLineWithOnePlaceholder() {
        val strings = englishStrings()
        val expected = listOf(
            "dialpad_line_offline",
            "dialpad_sim_no_service",
            "dialpad_sim_airplane",
            "dialpad_sim_absent",
            "dialpad_call_failed_offline"
        )
        for (key in expected) {
            val value = strings[key]
            assertTrue("missing string resource $key", value != null && value.isNotBlank())
            assertEquals("placeholder positions in $key", listOf(1), placeholders(value!!).map { it.first })
        }
        assertTrue(
            "offline reason uses the 'is offline' shape",
            strings.getValue("dialpad_line_offline").contains("is offline")
        )
        assertTrue(
            "race failure names the line going offline",
            strings.getValue("dialpad_call_failed_offline").contains("went offline")
        )
    }

    @Test
    fun bluetoothRefusalStrings_neutralTitleExists_messageHasOnePlaceholder() {
        // #856 merged: Bluetooth refusals carry their own neutral title string
        // and a one-placeholder not-connected message; the strict-routing
        // dialog title was removed by #750 Part A, so only string presence is
        // pinned here (the display model is gone).
        val strings = englishStrings()
        val title = strings.getValue("route_error_title_bluetooth")
        assertTrue(title.isNotBlank())
        val notConnected = strings.getValue("route_err_bluetooth_not_connected")
        assertEquals(listOf(1), placeholders(notConnected).map { it.first })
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
