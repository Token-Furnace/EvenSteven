package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #984: no issue numbers or developer switches in front of users. */
class InternalTextTest {

    @Test
    fun noStringShowsAnIssueNumber() {
        val issueRef = Regex("""<string [^>]*>[^<]*[(（]#\d+[)）][^<]*</string>""")
        val files = File("src/main/res").listFiles { f -> f.name.startsWith("values") }!!
            .map { File(it, "strings.xml") }.filter { it.exists() }
        assertTrue(files.isNotEmpty())
        val hits = files.flatMap { f -> issueRef.findAll(f.readText()).map { "${f.parentFile.name}: ${it.value}" } }
        assertEquals(emptyList<String>(), hits)
    }

    @Test
    fun developerToggleOnlyInDebugUnlessAlreadyOn() {
        assertTrue(showDeveloperToggle(debugBuild = true, alreadyOn = false))
        assertTrue(showDeveloperToggle(debugBuild = false, alreadyOn = true))
        assertFalse(showDeveloperToggle(debugBuild = false, alreadyOn = false))
    }
}
