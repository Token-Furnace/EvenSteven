package org.evensteven.phone.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Exhaustively audits EVERY localization strings.xml file in EvenSteven:
 * 1. Confirms all 19 requested locales exist and parse as valid XML.
 * 2. Confirms zero missing or blank string keys compared to default values/strings.xml.
 * 3. Confirms every positional format specifier (%1$s, %1$d, %2$s, %2$d) matches default
 *    EXACTLY and passes live String.format() without throwing IllegalFormatException.
 */
class LocalizationStressTest {

    private val requiredLocaleFolders = listOf(
        "values",          // English (default)
        "values-ar",       // Arabic (RTL)
        "values-be",       // Belarusian
        "values-de",       // German
        "values-es",       // Spanish
        "values-et",       // Estonian (Baltic)
        "values-fa",       // Persian / Farsi (RTL)
        "values-fi",       // Finnish
        "values-iw",       // Hebrew (RTL)
        "values-ja",       // Japanese
        "values-lt",       // Lithuanian (Baltic)
        "values-lv",       // Latvian (Baltic)
        "values-ru",       // Russian
        "values-ug",       // Uyghur (RTL)
        "values-uk",       // Ukrainian
        "values-zh-rCN",   // Chinese Simplified (China)
        "values-zh-rHK",   // Chinese Traditional (Hong Kong)
        "values-zh-rSG",   // Chinese Simplified (Singapore)
        "values-zh-rTW",   // Chinese Traditional (Taiwan)
    )

    private val placeholderRegex = Regex("""%(\d+)\$([sd])""")

    @Test
    fun all19Locales_validXml_completeKeys_andSafeFormatSpecifiers() {
        val resDir = locateResDir()
        assertTrue("Could not find app/src/main/res at ${resDir.absolutePath}", resDir.isDirectory)

        // #958, #1654, #1644 and #1507 ship in English only for v1.2.0 (Shri's decision).
        val englishOnly = setOf(
            "spam_chip_headline", "spam_chip_attribution",
            "screening_lookup_title",
            "screening_lookup_subtitle",
            "screening_lookup_consent_title",
            "screening_lookup_consent_when",
            "screening_lookup_consent_ip",
            "screening_lookup_consent_time",
            "screening_lookup_consent_app",
            "screening_lookup_consent_retention",
            "screening_lookup_consent_lines",
            "screening_lookup_consent_warns",
            "screening_lookup_turn_on",
            "screening_lookup_action_off",
            "screening_lookup_action_warn",
            "channel_network_change", "notif_network_change_title", "notif_network_change_text",
            "role_held_both_title", "role_held_both_body",
            "role_held_calls_title", "role_held_calls_body",
            "role_held_texts_title", "role_held_texts_body",
            "setup_texts_title", "setup_texts_body", "setup_texts_instructions",
        )
        val baseStrings = parseStringsXml(File(resDir, "values/strings.xml")) - englishOnly
        assertTrue("Base strings.xml must have keys", baseStrings.size >= 100)

        for (folder in requiredLocaleFolders) {
            val file = File(resDir, "$folder/strings.xml")
            assertTrue("Missing locale file: $folder/strings.xml", file.isFile)

            val localeStrings = parseStringsXml(file) - englishOnly
            assertEquals("String inventory for $folder", baseStrings.keys, localeStrings.keys)

            for ((key, baseValue) in baseStrings) {
                val localized = localeStrings[key]!!
                assertFalse("Blank value for key '$key' in $folder", localized.isBlank())

                val baseSpecs = extractPlaceholders(baseValue)
                val locSpecs = extractPlaceholders(localized)
                assertEquals(
                    "Format specifier mismatch in $folder for key '$key' (base='$baseValue', loc='$localized')",
                    baseSpecs,
                    locSpecs
                )

                // Execute real String.format to prove zero runtime IllegalFormatException
                if (locSpecs.isNotEmpty()) {
                    val maxIndex = locSpecs.maxOf { it.first }
                    val args = Array<Any>(maxIndex) { idx ->
                        val pos = idx + 1
                        val type = locSpecs.firstOrNull { it.first == pos }?.second ?: "s"
                        if (type == "d") 42 else "TestValue"
                    }
                    val formatted = String.format(localized, *args)
                    assertTrue("Formatted result blank for $folder/$key", formatted.isNotBlank())
                }
            }
        }
    }

    private fun extractPlaceholders(value: String): Set<Pair<Int, String>> =
        placeholderRegex.findAll(value)
            .map { it.groupValues[1].toInt() to it.groupValues[2] }
            .toSet()

    private fun parseStringsXml(file: File): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        val doc = factory.newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>(nodes.length)
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i)
            val name = elem.attributes.getNamedItem("name").nodeValue
            assertFalse("Duplicate $name in $file", map.containsKey(name))
            map[name] = elem.textContent
        }
        return map
    }

    private fun locateResDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res")
        )
        return candidates.firstOrNull { it.isDirectory } ?: candidates.first()
    }
}
