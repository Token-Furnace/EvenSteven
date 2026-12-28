package org.evensteven.phone.spamlist

import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.ui.settings.supportedCountriesText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #1393: the two spam-list refusals must name every country that
 * CallerCountry.VALIDATED_COUNTRIES accepts. The localized frames take the list
 * as %1$s and the runtime list is built from the constant, so this test checks
 * the wiring and that no locale hardcodes a stale list.
 */
class SpamListUnsupportedCountryTextTest {

    private val keys = listOf(
        "spam_list_unsupported_countries",
        "spam_list_error_unsupported",
    )
    private val countryCodePattern = Regex("""\b[A-Z]{2}\b""")

    private val localeFolders = listOf(
        "values",
        "values-ar",
        "values-be",
        "values-de",
        "values-es",
        "values-et",
        "values-fa",
        "values-fi",
        "values-iw",
        "values-ja",
        "values-lt",
        "values-lv",
        "values-ru",
        "values-ug",
        "values-uk",
        "values-zh-rCN",
        "values-zh-rHK",
        "values-zh-rSG",
        "values-zh-rTW",
    )

    @Test
    fun runtimeListIsEveryValidatedCountry() {
        val list = supportedCountriesText()
        assertEquals(CallerCountry.VALIDATED_COUNTRIES.sorted().joinToString(", "), list)
        assertEquals(
            CallerCountry.VALIDATED_COUNTRIES,
            countryCodePattern.findAll(list).map { it.value }.toSet(),
        )
    }

    @Test
    fun refusalTextsTakeTheCountryListAsAArgument() {
        val resDir = locateResDir()
        for (folder in localeFolders) {
            val strings = parseStringsXml(File(resDir, "$folder/strings.xml"))
            for (key in keys) {
                val text = strings.getValue(key)
                assertTrue("'$key' in $folder must use a format argument", text.contains("%1\$s"))
                assertFalse(
                    "'$key' in $folder must not hardcode a country list",
                    countryCodePattern.findAll(text).any { it.value in CallerCountry.VALIDATED_COUNTRIES },
                )
            }
        }
    }

    @Test
    fun defaultRefusalNamesEverySupportedCountryWhenFormatted() {
        val base = parseStringsXml(File(locateResDir(), "values/strings.xml"))
        val list = supportedCountriesText()
        for (key in keys) {
            val rendered = String.format(base.getValue(key), list)
            assertEquals(
                "Formatted '$key' must name every supported country",
                CallerCountry.VALIDATED_COUNTRIES,
                countryCodePattern.findAll(rendered).map { it.value }.toSet(),
            )
        }
    }

    private fun parseStringsXml(file: File): Map<String, String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = document.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>(nodes.length)
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as Element
            map[element.getAttribute("name")] = element.textContent
        }
        return map
    }

    private fun locateResDir(): File {
        val candidates = listOf(File("src/main/res"), File("app/src/main/res"))
        return candidates.firstOrNull { it.isDirectory } ?: candidates.first()
    }
}