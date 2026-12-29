package org.evensteven.phone.voicemail

import org.evensteven.phone.service.filetranscription.TimedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranscriptTextTest {
    private val words = listOf(TimedWord("Call", 300), TimedWord("me", 900), TimedWord("back", 1_500))

    @Test
    fun rangesFitTheWordsJoinedByOneSpace() {
        val text = words.joinToString(" ") { it.text }
        assertEquals(listOf("Call", "me", "back"), wordRanges(words).map { text.substring(it) })
    }

    @Test
    fun aTapFindsItsWordAlsoOnTheSpaceBehindItAndAtTheEnd() {
        val ranges = wordRanges(words)
        assertEquals(listOf(0, 0, 0, 1, 1, 2, 2), listOf(0, 3, 4, 5, 7, 8, 12).map { wordAt(ranges, it) })
        assertNull(wordAt(ranges, 40))
        assertNull(wordAt(emptyList(), 0))
    }

    @Test
    fun theSpokenWordFollowsTheSoundAndUnknownTimesMarkNothing() {
        assertEquals(listOf(null, 0, 1, 2), listOf(0, 300, 1_499, 9_000).map { wordSpoken(words, it) })
        assertNull(wordSpoken(words.map { it.copy(atMs = -1) }, 500))
    }

    @Test
    fun playingStartsALittleBeforeTheWord() = assertEquals(listOf(0, 1_100), listOf(words[0], words[2]).map(::playFrom))

    @Test
    fun callersHaveTheNameOnTopAndNoNameWithoutAContact() {
        val format = { n: String -> if (n.length == 10) "(${n.take(3)}) ${n.substring(3, 6)}-${n.drop(6)}" else null }
        assertEquals(VoicemailCaller("Marie", "(555) 555-0142"), callerShown("5555550142", " Marie ", format))
        assertEquals(VoicemailCaller(null, "(555) 555-0142"), callerShown("5555550142", "", format))
        assertEquals(VoicemailCaller(null, "777"), callerShown("777", null, format))
        assertEquals(VoicemailCaller(null, null), callerShown(null, null, format))
    }
}
