package org.evensteven.phone.i18n

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #971: search and sort must not treat accented letters as strangers. */
class AccentSearchTest {
    @Test
    fun plainQueryFindsAccentedName() {
        assertTrue(TelephoneSearch.literalContains("Émilie Accent", "emilie"))
        assertTrue(TelephoneSearch.literalContains("E\u0301milie", "ÉMI"))
        assertTrue(TelephoneSearch.literalContains("Zoe", "zoë"))
        assertFalse(TelephoneSearch.literalContains("Émilie", "amelie"))
        assertFalse(TelephoneSearch.literalContains("Émilie", "  "))
    }

    @Test
    fun japaneseVoicingMarksStayDistinct() {
        assertFalse(TelephoneSearch.literalContains("が", "か"))
    }

    @Test
    fun contactsAreSortedForTheLocale() {
        val source = File("src/main/java/org/evensteven/phone/ui/ContactsTab.kt").readText()
        assertTrue(source.contains("DISPLAY_NAME} COLLATE LOCALIZED ASC"))
    }
}
