package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenNumbersTest {
    private fun digits(text: String) = spokenNumbers(text.split(" ")).map { it.digits }

    @Test
    fun writtenAndSpokenNumbersAreFound() {
        assertEquals(listOf("5550199"), digits("Call me at 555-0199."))
        assertEquals(listOf("9025550199"), digits("It is (902) 555 0199, thanks"))
        assertEquals(listOf("+19025550199"), digits("Use +1 902-555-0199 please"))
        assertEquals(listOf("9025550199"), digits("nine oh two, five five five, zero one nine nine."))
        assertEquals(listOf("9025550100"), digits("nine oh two triple five oh one double oh"))
    }

    @Test
    fun shortNumbersTimesPricesAndDatesAreNot() {
        for (text in listOf("Dial 911 now", "nine one one", "at 4:30", "pay 19.99 today", "on 2026-12-29", "room 5550", "one or two")) {
            assertEquals(text, emptyList<String>(), digits(text))
        }
    }

    /** As the S25 wrote them down on 2026-12-29. */
    @Test
    fun tensAndHundredsArePartOfANumber() {
        assertEquals(listOf("9025550134"), digits("nine oh two five fifty five zero one three four thanks bye"))
        assertEquals(listOf("9025550130"), digits("nine oh two five fifty five zero one thirty"))
        assertEquals(listOf("8005550112"), digits("eight hundred five five five zero one twelve"))
        assertEquals(listOf("9025550134"), digits("nine hundred two five five five zero one thirty four"))
        assertEquals(listOf("5065550188"), digits("five hundred six five five five zero one eight eight"))
        assertEquals(emptyList<String>(), digits("three hundred forty two dollars eighteen cents"))
        assertEquals(emptyList<String>(), digits("at two thirty on the twenty first"))
    }

    @Test
    fun aNumberWithAMissingDigitIsNotOffered() {
        assertEquals(emptyList<String>(), digits("five oh six five five zero one eight eight"))
        assertEquals(emptyList<String>(), digits("one five five five zero one nine nine"))
        assertEquals(listOf("+442079460958"), digits("+44 20 7946 0958"))
    }

    @Test
    fun twoNumbersInTwoSentencesStayApart() =
        assertEquals(listOf("5550199", "5550123"), digits("Home is 555-0199. Work is 555-0123."))

    @Test
    fun theWordRangeCoversTheNumberOnly() =
        assertEquals(listOf(SpokenNumber(2, 3, "5550199")), spokenNumbers("Call me 555 0199, bye".split(" ")))
}
