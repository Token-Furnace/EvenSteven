package org.evensteven.phone.service.filetranscription

import org.junit.Assert.assertEquals
import org.junit.Test

class TimedWordsTest {
    @Test
    fun piecesJoinIntoWordsWithTheTimeOfTheirFirstPiece() = assertEquals(
        listOf(TimedWord("Hello,", 480), TimedWord("five", 1200)),
        timedWords(listOf(" Hel", "lo", ",", "\u2581fi", "ve"), listOf(.48f, .56f, .64f, 1.2f, 1.28f)),
    )

    @Test
    fun theFirstPieceNeedsNoSpaceAndEmptyPiecesAreSkipped() = assertEquals(
        listOf(TimedWord("Hi", 0)), timedWords(listOf("Hi", " "), listOf(0f, 1f)),
    )

    @Test
    fun aSpaceOfItsOwnBeginsANewWord() = assertEquals(
        listOf(TimedWord("the", 0), TimedWord("river", 200)),
        timedWords(listOf(" the", " ", "riv", "er"), listOf(0f, .1f, .2f, .3f)),
    )

    @Test
    fun piecesWithoutAsManyTimesGiveNothing() = assertEquals(emptyList<TimedWord>(), timedWords(listOf("Hi"), emptyList()))
}
