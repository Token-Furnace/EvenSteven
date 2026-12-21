package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.LineMessaging
import org.evensteven.phone.messaging.ProviderSendPolicy
import org.evensteven.phone.messaging.SmsLength
import org.evensteven.phone.messaging.SmsLength.ComposerHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the composer counter: the [ThreadUiState] hint (which
 * passes `line = null`) and [composerCounterLines] for token and picture hints.
 *
 * C1 gives a token text over 160 bytes a 2048-byte limit (long token text),
 * so 161 bytes is not over limit; 2049 bytes is.
 */
class MessagesComposerCounterTest {

    private fun smsHint(text: String, hasPicture: Boolean = false): ComposerHint =
        SmsLength.composerHint(text, hasPicture, line = null, way = ProviderSendPolicy.Way.SIP)

    private fun tokenHint(text: String, hasPicture: Boolean = false): ComposerHint =
        SmsLength.composerHint(
            text,
            hasPicture,
            line = LineMessaging(token = true, relay = false),
            way = ProviderSendPolicy.Way.PROVIDER
        )

    @Test
    fun hintIsHiddenBelow120CharsAndShownAt120() {
        val hidden = ThreadUiState(draft = "a".repeat(119)).composerHint
        assertFalse(hidden.show)
        assertTrue(composerCounterLines(hidden).isEmpty())

        val shown = ThreadUiState(draft = "a".repeat(120)).composerHint
        assertTrue(shown.show)
        assertEquals(
            listOf(ComposerCounterLine(ComposerCounterKind.CHARACTERS, chars = 120)),
            composerCounterLines(shown)
        )
    }

    @Test
    fun oneSixtyOneGsmCharsShowsTwoTexts() {
        val hint = ThreadUiState(draft = "a".repeat(161)).composerHint
        assertEquals(161, hint.chars)
        assertEquals(2, hint.parts)
        assertEquals(
            listOf(ComposerCounterLine(ComposerCounterKind.MULTIPLE_TEXTS, chars = 161, parts = 2)),
            composerCounterLines(hint)
        )
    }

    @Test
    fun emojiIn71CharsShowsTwoTextsAndSpecialLine() {
        val draft = "a".repeat(70) + "😀"
        val hint = ThreadUiState(draft = draft).composerHint
        assertEquals(71, hint.chars)
        assertEquals(2, hint.parts)
        assertTrue(hint.special)
        assertEquals(
            listOf(
                ComposerCounterLine(ComposerCounterKind.MULTIPLE_TEXTS, chars = 71, parts = 2),
                ComposerCounterLine(ComposerCounterKind.SPECIAL_CHARACTERS)
            ),
            composerCounterLines(hint)
        )
    }

    @Test
    fun tokenLineWith150CharsAndEmojiShows160ByteLimit() {
        val draft = "a".repeat(149) + "😀"
        val hint = tokenHint(draft)
        assertEquals(150, hint.chars)
        assertEquals(153, hint.bytes)
        assertEquals(160, hint.limitBytes)
        assertFalse(hint.overLimit)
        assertEquals(
            listOf(
                ComposerCounterLine(ComposerCounterKind.BYTES, bytes = 153, limitBytes = 160),
                ComposerCounterLine(ComposerCounterKind.SPECIAL_CHARACTERS)
            ),
            composerCounterLines(hint)
        )
    }

    @Test
    fun tokenLineWith161BytesUsesTheLongTokenLimit() {
        // C1: a token text over 160 bytes is a long token text with a 2048-byte
        // limit, not an over-limit draft.
        val draft = "a".repeat(157) + "😀"
        val hint = tokenHint(draft)
        assertEquals(161, hint.bytes)
        assertEquals(2048, hint.limitBytes)
        assertFalse(hint.overLimit)
        assertEquals(
            listOf(
                ComposerCounterLine(ComposerCounterKind.BYTES, bytes = 161, limitBytes = 2048),
                ComposerCounterLine(ComposerCounterKind.SPECIAL_CHARACTERS)
            ),
            composerCounterLines(hint)
        )
    }

    @Test
    fun tokenLineOver2048BytesIsOverLimit() {
        val hint = tokenHint("a".repeat(2049))
        assertEquals(2049, hint.bytes)
        assertEquals(2048, hint.limitBytes)
        assertTrue(hint.overLimit)
        assertEquals(
            listOf(ComposerCounterLine(ComposerCounterKind.TOO_LONG)),
            composerCounterLines(hint)
        )
    }

    @Test
    fun pictureShowsPictureLineWithoutPartsLine() {
        val hint = smsHint("a".repeat(161), hasPicture = true)
        assertEquals(2, hint.parts)
        assertFalse(hint.overLimit)
        assertEquals(
            listOf(ComposerCounterLine(ComposerCounterKind.PICTURE)),
            composerCounterLines(hint, hasPicture = true)
        )
    }

    @Test
    fun tokenPictureShowsPictureLineWithoutBytesLine() {
        val hint = tokenHint("a".repeat(200), hasPicture = true)
        assertEquals(2048, hint.limitBytes)
        assertEquals(
            listOf(ComposerCounterLine(ComposerCounterKind.PICTURE)),
            composerCounterLines(hint, hasPicture = true)
        )
    }

    @Test
    fun stateCounterWithoutLineKindShowsCharactersAndPartsOnly() {
        val hint = ThreadUiState(draft = "a".repeat(200)).composerHint
        assertNull(hint.limitBytes)
        assertFalse(hint.overLimit)
        assertEquals(
            listOf(ComposerCounterLine(ComposerCounterKind.MULTIPLE_TEXTS, chars = 200, parts = 2)),
            composerCounterLines(hint)
        )
    }

    @Test
    fun draftReducerKeepsTheCounterInSync() {
        var state = ThreadUiState(draft = "a".repeat(10))
        assertFalse(state.composerHint.show)

        state = reduceThreadUiState(state, ThreadUiEvent.DraftChanged("a".repeat(161)))
        assertEquals(161, state.composerHint.chars)
        assertEquals(2, state.composerHint.parts)
        assertEquals(
            listOf(ComposerCounterLine(ComposerCounterKind.MULTIPLE_TEXTS, chars = 161, parts = 2)),
            composerCounterLines(state.composerHint)
        )

        state = reduceThreadUiState(state, ThreadUiEvent.SendSucceeded())
        assertFalse(state.composerHint.show)
        assertTrue(composerCounterLines(state.composerHint).isEmpty())
    }
}