package org.evensteven.phone.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Issue #9 salvage: RTL/mixed-direction display safety and a locale change
 * while an optional feature is installed.
 *
 * Pure JVM regression with synthetic inputs only; no Android framework.
 * Device-dependent layout checks are not faked here.
 */
class RtlDisplaySafetyTest {

    @Test
    fun rtlAndMixedDirectionPhoneNumbers_areSafeForDialpadAndLinePicker() {
        val longRtlName = "جهة اتصال طويلة جدا جدا جدا للاختبار مع رقم مختلط"
        val mixedNumber = "+972 55-123-4567 ext. ٣٤"
        val mixedSip = "alice+مرحبا@example.com"

        // dial pad: phone numbers must render as LTR-isolated content regardless of RTL UI
        val dialpad = RtlDisplaySafety.dialpadDisplayNumber(mixedNumber)
        assertTrue("dialpad must preserve digits", dialpad.contains("972"))
        assertTrue("dialpad must be bidi-safe LTR", RtlDisplaySafety.isBidiSafeLtr(dialpad))
        assertFalse(
            "raw mixed number should be detected as mixed direction",
            RtlDisplaySafety.isPureLtrNumber(mixedNumber)
        )

        // line picker: long RTL label and mixed-direction number must be safely isolated for display
        val pickerLabel = RtlDisplaySafety.linePickerDisplayLabel(longRtlName, mixedNumber)
        assertTrue("picker label must keep name", pickerLabel.contains(longRtlName))
        assertTrue("picker label must keep number", pickerLabel.contains("972"))
        assertTrue("picker label must be bidi-safe", RtlDisplaySafety.isBidiSafeDisplay(pickerLabel))

        val sipLabel = RtlDisplaySafety.linePickerDisplayLabel("اسم عربي", mixedSip)
        assertTrue("sip label keeps address", sipLabel.contains("example.com"))
        assertTrue("sip label bidi-safe", RtlDisplaySafety.isBidiSafeDisplay(sipLabel))

        // control: ASCII-only number is already LTR-safe
        assertTrue(RtlDisplaySafety.isPureLtrNumber("+1 555-0100"))
        assertTrue(RtlDisplaySafety.isBidiSafeLtr(RtlDisplaySafety.dialpadDisplayNumber("+1 555-0100")))

        // discriminating assertions (mutation-proven by independent check):
        // containsRtl/isBidiSafeLtr/isBidiSafeDisplay must actually detect RTL,
        // not vacuously return the expected polarity.
        assertTrue(RtlDisplaySafety.containsRtl(mixedNumber))
        assertTrue(RtlDisplaySafety.containsRtl("שלום"))
        assertFalse(RtlDisplaySafety.containsRtl("+1 555-0100"))
        assertFalse(RtlDisplaySafety.isBidiSafeLtr(mixedNumber))
        assertFalse(RtlDisplaySafety.isBidiSafeLtr("שלום"))
        assertFalse(RtlDisplaySafety.isBidiSafeDisplay("name • " + mixedNumber))
        assertTrue(RtlDisplaySafety.isBidiSafeDisplay(pickerLabel))

        // idempotence: already-isolated input is not re-wrapped
        assertEquals(dialpad, RtlDisplaySafety.dialpadDisplayNumber(dialpad))

        // empty number segment: no trailing separator
        assertEquals("name", RtlDisplaySafety.linePickerDisplayLabel("name", ""))
    }

    @Test
    fun localeChangeWhileFeatureInstalled_usesSelectedLocaleInventory() {
        val tmp = Files.createTempDirectory("es9-feature").toFile()
        try {
            val res = File(tmp, "feature-demo/src/main/res")
            writeStrings(
                File(res, "values/strings.xml"),
                mapOf("feature_name" to "Demo feature", "dial_hint" to "Call %1\$s")
            )
            writeStrings(
                File(res, "values-ar/strings.xml"),
                mapOf("feature_name" to "ميزة تجريبية", "dial_hint" to "اتصل بـ %1\$s")
            )
            writeStrings(
                File(res, "values-iw/strings.xml"),
                mapOf("feature_name" to "תכונת הדגמה", "dial_hint" to "התקשר אל %1\$s")
            )

            val roots = featureResRoots(tmp)
            assertEquals("feature res root should be discovered", listOf(res.canonicalFile), roots)

            val advertised = listOf("en", "ar", "iw")
            val inventories = advertised.associateWith { tag ->
                readStrings(File(res, "${localeFolder(tag)}/strings.xml"))
            }
            // locale change while feature is installed: selecting a locale resolves that locale's values
            assertEquals("Demo feature", inventories.getValue("en").getValue("feature_name"))
            assertEquals("ميزة تجريبية", inventories.getValue("ar").getValue("feature_name"))
            assertEquals("תכונת הדגמה", inventories.getValue("iw").getValue("feature_name"))

            // the installed feature ships the same keys for every advertised locale;
            // full format/plural parity is owned by scripts/check_locale_parity.py on main
            val baseKeys = inventories.getValue("en").keys
            for (locale in advertised) {
                assertEquals("key set mismatch for $locale", baseKeys, inventories.getValue(locale).keys)
            }

            // simulate locale change by re-reading the selected locale only (as a config change would)
            val changed = readStrings(File(res, "values-ar/strings.xml"))
            assertEquals("ميزة تجريبية", changed["feature_name"])

            // production helpers must classify the installed feature's own
            // strings correctly in each selected locale (ASCII hint safe,
            // Arabic/Hebrew feature names need isolation on the dialpad path)
            assertFalse(RtlDisplaySafety.containsRtl(inventories.getValue("en").getValue("feature_name")))
            assertTrue(RtlDisplaySafety.containsRtl(inventories.getValue("ar").getValue("feature_name")))
            assertTrue(RtlDisplaySafety.containsRtl(inventories.getValue("iw").getValue("feature_name")))
            val arDialHint = inventories.getValue("ar").getValue("dial_hint")
            assertTrue(RtlDisplaySafety.isBidiSafeLtr(RtlDisplaySafety.dialpadDisplayNumber(arDialHint)))
            assertEquals(
                RtlDisplaySafety.dialpadDisplayNumber(arDialHint),
                RtlDisplaySafety.dialpadDisplayNumber(RtlDisplaySafety.dialpadDisplayNumber(arDialHint))
            )
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun writeStrings(file: File, values: Map<String, String>) {
        file.parentFile.mkdirs()
        val body = buildString {
            appendLine("""<?xml version="1.0" encoding="utf-8"?>""")
            appendLine("<resources>")
            for ((k, v) in values) {
                appendLine("    <string name=\"$k\">${xmlEscape(v)}</string>")
            }
            appendLine("</resources>")
        }
        file.writeText(body)
    }

    private fun xmlEscape(value: String): String =
        value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun readStrings(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>(nodes.length)
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            val name = node.attributes.getNamedItem("name").nodeValue
            map[name] = node.textContent ?: ""
        }
        return map
    }

    private fun localeFolder(tag: String): String = if (tag == "en") "values" else "values-$tag"

    private fun featureResRoots(root: File): List<File> =
        root.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".git" && it.name != ".gradle" && it.name != "out" }
            .filter { it.isDirectory && it.name == "res" && File(it, "values/strings.xml").isFile }
            .map { it.canonicalFile }
            .sortedBy { it.path }
            .toList()
}
