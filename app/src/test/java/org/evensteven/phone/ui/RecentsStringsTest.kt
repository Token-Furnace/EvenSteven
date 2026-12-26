package org.evensteven.phone.ui

import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #833 tests-only slice J4b: recents strings contract for honest call-failure
 * reporting -- the FAILED-call TalkBack label [history_failed] must exist in
 * every advertised locale (base + 18 locale dirs = 19), never blank, and carry
 * no percent format args (no % args rule). Locale parity itself
 * (scripts/check_locale_parity.py --root . --strict) must stay failures=0 with
 * the 13 rtl-ltr-pin warning baseline unchanged.
 */
class RecentsStringsTest {

    private val requiredLocaleFolders = listOf(
        "values", "values-ar", "values-be", "values-de", "values-es", "values-et",
        "values-fa", "values-fi", "values-iw", "values-ja", "values-lt", "values-lv",
        "values-ru", "values-ug", "values-uk", "values-zh-rCN", "values-zh-rHK",
        "values-zh-rSG", "values-zh-rTW"
    )

    @Test
    fun history_failed_presentInAll19Locales_neverBlank_noPercentArgs() {
        val resDir = locateResDir()
        assertTrue("Could not find app/src/main/res at ${resDir.absolutePath}", resDir.isDirectory)
        var foldersChecked = 0
        for (folder in requiredLocaleFolders) {
            val file = File(resDir, "$folder/strings.xml")
            assertTrue("Missing locale file: $folder/strings.xml", file.isFile)
            val strings = parseStringsXml(file)
            val value = strings["history_failed"]
            assertTrue(
                "history_failed missing or blank in $folder",
                value != null && value.isNotBlank()
            )
            assertFalse(
                "history_failed carries percent args in $folder: '$value'",
                value!!.contains('%')
            )
            foldersChecked++
        }
        assertEquals(19, foldersChecked)
    }

    @Test
    fun history_failed_resourceId_distinctAndNonZero() {
        assertNotEquals(0, R.string.history_failed)
        assertNotEquals(R.string.history_failed, R.string.history_missed)
        assertNotEquals(R.string.history_failed, R.string.history_outgoing)
        assertNotEquals(R.string.history_failed, R.string.history_declined)
        assertNotEquals(R.string.history_failed, R.string.history_blocked)
        assertNotEquals(R.string.history_failed, R.string.history_elsewhere)
        assertNotEquals(R.string.history_failed, R.string.history_voicemail)
        assertNotEquals(R.string.history_failed, R.string.history_unknown)
    }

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
