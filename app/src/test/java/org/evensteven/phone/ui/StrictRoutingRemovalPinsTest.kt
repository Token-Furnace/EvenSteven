package org.evensteven.phone.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #750 Part A source pins:
 *  - the modal "Call blocked (Strict routing)" dialog, its model and title
 *    string are gone from code and ALL locale string files;
 *  - the dialpad wires live availability to grey/disabled buttons and renders
 *    the one inline reason line (testTag dialpad_reason_line, TalkBack text);
 *  - the refusal path feeds an inline failure line instead of a modal.
 */
class StrictRoutingRemovalPinsTest {

    private fun source(rel: String): String {
        val candidates = listOf(File(rel), File("app/$rel"))
        return candidates.first { it.exists() }.readText()
    }

    private fun mainKotlinFiles(): List<File> {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private fun stringFiles(): List<File> {
        val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.exists() }
        return res.listFiles()!!.filter { it.isDirectory && it.name.startsWith("values") }
            .map { File(it, "strings.xml") }.filter { it.isFile }
    }

    @Test
    fun noStrictRoutingDialogRemnantsInMainCode() {
        val banned = listOf(
            "StrictRouteErrorDialog",
            "strictRouteErrorDisplay",
            "StrictRouteErrorDisplay",
            "route_error_title\"",
            "strict_route_error",
            "Call blocked (Strict routing)",
            "strict routing dialog",
            "Strict routing"
        )
        for (file in mainKotlinFiles()) {
            val text = file.readText()
            for (needle in banned) {
                assertFalse(
                    "${file.path} still contains forbidden dialog remnant: $needle",
                    text.contains(needle)
                )
            }
            assertFalse(
                "${file.path} still references a dialog title resource",
                text.contains("R.string.route_error_title")
            )
        }
    }

    @Test
    fun noCallBlockedStrictRoutingStringInAnyLocale() {
        val files = stringFiles()
        assertTrue("expected locale string files, found ${files.size}", files.size >= 10)
        for (file in files) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i)
                val name = el.attributes.getNamedItem("name").nodeValue
                val value = el.textContent
                assertFalse("${file.path}: route_error_title must be removed", name == "route_error_title")
                assertFalse(
                    "${file.path}: 'Call blocked (Strict routing)' must be gone",
                    value.contains("Call blocked (Strict routing)")
                )
            }
        }
    }

    @Test
    fun newInlineReasonStringsExistInBaseWithLinePlaceholder() {
        val base = stringFiles().first { it.parentFile.name == "values" }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(base)
        val nodes = doc.getElementsByTagName("string")
        val map = HashMap<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i)
            map[el.attributes.getNamedItem("name").nodeValue] = el.textContent
        }
        for (key in listOf(
            "dialpad_line_offline",
            "dialpad_sim_no_service",
            "dialpad_sim_airplane",
            "dialpad_sim_absent",
            "dialpad_call_failed_offline"
        )) {
            val value = map[key]
            assertTrue("missing $key", value != null && value.contains("%1\$s"))
        }
    }

    @Test
    fun dialpadSheet_wiresAvailabilityToGreyButtonsAndInlineReason() {
        val sheet = source("src/main/java/org/evensteven/phone/ui/dialpad/DialpadSheet.kt")
        assertTrue(sheet.contains("selectedLineAvailability("))
        assertTrue(sheet.contains("dialpadDualAvailability("))
        assertTrue(sheet.contains("DialpadReasonLine("))
        assertTrue(sheet.contains("dialpadReasonFor("))
        assertTrue(sheet.contains("dialpadCallFailure"))
        // Grey binding at call sites: enabled must be gated by availability.
        assertTrue(
            "single call button must bind availability",
            Regex("enabled\\s*=\\s*[^\\n]*availability[^\\n]*").containsMatchIn(sheet) ||
                Regex("enabled\\s*=\\s*[^\\n]*canCall[^\\n]*").containsMatchIn(sheet) ||
                sheet.contains("availabilityUsable")
        )
        val buttons = source("src/main/java/org/evensteven/phone/ui/dialpad/DialpadCallButtons.kt")
        assertTrue(buttons.contains("enabled = state.canCallSim"))
        assertTrue(buttons.contains("enabled = state.canCallSip"))
    }

    @Test
    fun dialpadReasonLine_hasStableTagAndTalkBackSemantics() {
        val banners = source("src/main/java/org/evensteven/phone/ui/dialpad/DialpadStatusBanners.kt")
        assertTrue(banners.contains("\"dialpad_reason_line\""))
        assertTrue(banners.contains("contentDescription = reason"))
        assertTrue(banners.contains("liveRegion"))
    }

    @Test
    fun mainActivity_inlineFailureInsteadOfDialog() {
        val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt")
        assertFalse(main.contains("StrictRouteErrorDialog"))
        assertTrue(main.contains("dialpadCallFailure"))
        assertTrue(main.contains("CallPlacementResult.Blocked"))
        // Only an unregistered line "went offline"; every other refusal shows its own message.
        val blocked = main.substringAfter("is CallPlacementResult.Blocked ->").substringBefore("MainPermissionDecisions")
        assertTrue(blocked.contains("if (result.lineOffline)"))
        assertTrue(blocked.contains("result.message"))
    }

    @Test
    fun refusals_areShownByOneRelay_andExternalRequestsNeverFallBackToAnotherLine() {
        // Android wiring only; the behaviour is covered by CallNoticesTest.
        assertTrue(source("src/main/java/org/evensteven/phone/EvenStevenApp.kt").contains("CallNotices.relay("))
        val intent = source("src/main/java/org/evensteven/phone/ui/CallIntentActivity.kt")
        assertFalse(intent.contains("openPicker = false"))
        val blocked = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt")
            .substringAfter("is CallPlacementResult.Blocked ->")
        assertTrue(
            "only an open dialpad may consume a refusal before the relay",
            blocked.substringBefore("consumeCallError()").contains("if (showDialpad)")
        )
    }

    @Test
    fun incallActivity_noModalDialogForErrors() {
        val incall = source("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
        assertFalse(incall.contains("StrictRouteErrorDialog"))
        assertTrue(incall.contains("InCallNoticeBanner("))
    }
}
