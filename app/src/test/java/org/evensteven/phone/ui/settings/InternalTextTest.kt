package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #984: no issue numbers or developer switches in front of users. */
class InternalTextTest {

    private val localeStringFiles: List<File> =
        File("src/main/res").listFiles { f -> f.name.startsWith("values") }!!
            .map { File(it, "strings.xml") }.filter { it.exists() }

    @Test
    fun noStringShowsAnIssueNumber() {
        val issueRef = Regex("""<string [^>]*>[^<]*[(（]#\d+[)）][^<]*</string>""")
        val files = localeStringFiles
        assertTrue(files.isNotEmpty())
        val hits = files.flatMap { f -> issueRef.findAll(f.readText()).map { "${f.parentFile.name}: ${it.value}" } }
        assertEquals(emptyList<String>(), hits)
    }

    @Test
    fun transcriptTapSubtitleIsPlainUserLanguageInEveryLocale() {
        val entry = Regex("""<string name="transcript_tap_subtitle">(.*?)</string>""")
        val offenders = localeStringFiles.filter { f ->
            val value = entry.find(f.readText())?.groupValues?.get(1) ?: ""
            value.contains("spike", ignoreCase = true) ||
                value.contains("(#") ||
                value.isBlank()
        }
        assertEquals(
            "transcript_tap_subtitle must be plain user language in every locale",
            emptyList<String>(),
            offenders.map { "${it.parentFile?.name ?: it.name}/strings.xml" }
        )
    }

    @Test
    fun developerToggleOnlyInDebugUnlessAlreadyOn() {
        assertTrue(showDeveloperToggle(debugBuild = true, alreadyOn = false))
        assertTrue(showDeveloperToggle(debugBuild = false, alreadyOn = true))
        assertFalse(showDeveloperToggle(debugBuild = false, alreadyOn = false))
    }
}
