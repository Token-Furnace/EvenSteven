package org.evensteven.phone.ui

import java.io.File
import java.util.regex.Pattern
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1190 source guard for the search field's screen-reader name: the
 * shared topBar search row must name the field with the existing
 * [R.string.search_hint] string, empty or filled, while the decorative hint
 * drawn behind the field stays out of the accessibility tree so TalkBack
 * reads the field's name once. The runtime semantics case lives in androidTest
 * (MainActivitySearchFieldSemanticsTest); the field needs the Compose runtime,
 * so this guard pins the host wiring here.
 */
class MainActivitySearchFieldGuardTest {
    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    ).first { it.exists() }.readText()

    @Test
    fun fieldCarriesSearchHintAsConstantContentDescription() {
        val label = Pattern.compile("val (\\w+) = stringResource\\(R\\.string\\.search_hint\\)")
            .matcher(source)
        assertTrue(
            "the field label must be captured from R.string.search_hint in a val before the field",
            label.find()
        )
        val labelName = label.group(1)
        val fieldBlock = source.substringAfter("BasicTextField(")
            .substringBefore("\n                                if (compactSearch")
        assertTrue(
            "BasicTextField must carry the captured label as its contentDescription",
            fieldBlock.contains(".semantics { contentDescription = $labelName }")
        )
        val assignment = fieldBlock.substringAfter(".semantics { contentDescription = ")
            .substringBefore("}")
        assertEquals(
            "the contentDescription must be the constant label, not an expression on query",
            labelName,
            assignment.trim()
        )
        assertTrue(
            "the val must sit before the field so the modifier chain can use it",
            source.indexOf("val $labelName =") < source.indexOf("BasicTextField(")
        )
    }

    @Test
    fun hintTextBehindTheFieldStaysOutOfTalkBack() {
        val hintBlock = source.substringAfter("if (searchQuery.isEmpty()) {")
            .substringBefore("BasicTextField(")
        assertTrue(
            "the decorative hint Text must exist behind the empty field",
            hintBlock.contains("text = stringResource(R.string.search_hint)")
        )
        assertTrue(
            "the hint Text must be cleared from the accessibility tree",
            hintBlock.contains("clearAndSetSemantics")
        )
        assertEquals(
            "exactly one clearAndSetSemantics call in MainActivity.kt (the hint Text)",
            1,
            source.split("clearAndSetSemantics { }").size - 1
        )
        assertTrue(
            "the hint must keep its visible text (only semantics cleared)",
            hintBlock.contains("overflow = TextOverflow.Ellipsis")
        )
    }
}
