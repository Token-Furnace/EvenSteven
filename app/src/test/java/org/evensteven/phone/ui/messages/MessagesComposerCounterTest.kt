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
 * #949: on a token-only line without a picture the direct port's limit is
 * 160 characters (String.length), not bytes, so the hint claims no byte
 * limit there; with a picture the 2048 limit applies.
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
    fun tokenLineWith150CharsAndEmojiIsMultiPartAndClaimsNoByteLimit() {
        // 153 bytes, but UCS-2 and so more than one SMS part (3GPP TS 23.040, 9.2.3.24.1).
        // #949: 151 characters (String.length), so the token port sends it;
        // no byte limit is claimed on a token-only line without a picture.
        val draft = "a".repeat(149) + "😀"
        val hint = tokenHint(draft)
        assertEquals(150, hint.chars)
        assertEquals(153, hint.bytes)
        assertNull(hint.limitBytes)
        assertFalse(hint.overLimit)
        assertEquals(
            listOf(
                ComposerCounterLine(ComposerCounterKind.MULTIPLE_TEXTS, chars = 150, parts = 3),
                ComposerCounterLine(ComposerCounterKind.SPECIAL_CHARACTERS)
            ),
            composerCounterLines(hint)
        )
    }

    @Test
    fun tokenLineOver160BytesButUnder160CharactersIsNotOverLimit() {
        // #949: the port counts characters (String.length 159 here), not
        // bytes, so 161 bytes is not an over-limit draft on a token line.
        val draft = "a".repeat(157) + "😀"
        val hint = tokenHint(draft)
        assertEquals(161, hint.bytes)
        assertNull(hint.limitBytes)
        assertFalse(hint.overLimit)
        assertEquals(
            listOf(
                ComposerCounterLine(ComposerCounterKind.MULTIPLE_TEXTS, chars = 158, parts = 3),
                ComposerCounterLine(ComposerCounterKind.SPECIAL_CHARACTERS)
            ),
            composerCounterLines(hint)
        )
    }

    @Test
    fun tokenLineOver2048BytesIsOverLimit() {
        val hint = tokenHint("a".repeat(2049))
        assertEquals(2049, hint.bytes)
        // #949: without a picture the token-only hint has no byte limit;
        // 2049 characters is over the port's 160-character limit anyway.
        assertNull(hint.limitBytes)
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

    // ── the open thread's real line, as MessagesTab passes it ──

    private val both = LineMessaging(token = true, relay = true)
    private val relayOnly = LineMessaging(token = false, relay = true)
    private val tokenOnly = LineMessaging(token = true, relay = false)

    private fun shown(draft: String, line: LineMessaging?, peer: String = "9025550100", hasPicture: Boolean = false) =
        ThreadUiState(draft = draft, peer = peer, line = line, hasPicture = hasPicture)
            .let { composerCounterLines(it.composerHint, it.hasPicture) }

    private fun kinds(lines: List<ComposerCounterLine>) = lines.map { it.kind }

    @Test
    fun threadOnALineWithARelayShowsBytesAndTooLong() {
        for (line in listOf(both, relayOnly)) {
            assertEquals(
                listOf(ComposerCounterLine(ComposerCounterKind.BYTES, bytes = 200, limitBytes = 2048)),
                shown("a".repeat(200), line)
            )
            assertEquals(listOf(ComposerCounterKind.BYTES), kinds(shown("a".repeat(2048), line)))
            assertEquals(listOf(ComposerCounterKind.TOO_LONG), kinds(shown("a".repeat(2049), line)))
            // 80 Cyrillic letters: 2 SMS parts but 160 bytes, already the relay's 2048-byte limit.
            assertEquals(
                ComposerCounterLine(ComposerCounterKind.BYTES, bytes = 160, limitBytes = 2048),
                shown("я".repeat(80), line).first()
            )
        }
    }

    @Test
    fun tokenOnlyThreadIsTooLongFrom161Characters() {
        assertEquals(listOf(ComposerCounterKind.CHARACTERS), kinds(shown("a".repeat(160), tokenOnly)))
        assertEquals(listOf(ComposerCounterKind.TOO_LONG), kinds(shown("a".repeat(161), tokenOnly)))
        // Not a phone number: goes by SIP, the token's limit does not apply.
        assertEquals(listOf(ComposerCounterKind.MULTIPLE_TEXTS), kinds(shown("a".repeat(161), tokenOnly, peer = "alice@example.com")))
    }

    @Test
    fun tokenOnlyThreadHintMatchesThePortWithEmojiAndWithAPicture() {
        // The port compares String.length: an emoji counts as two, so
        // 158 letters + emoji is its 160 limit and 159 + emoji is over.
        assertEquals(
            listOf(ComposerCounterKind.MULTIPLE_TEXTS, ComposerCounterKind.SPECIAL_CHARACTERS),
            kinds(shown("a".repeat(158) + "😀", tokenOnly))
        )
        assertEquals(listOf(ComposerCounterKind.TOO_LONG), kinds(shown("a".repeat(159) + "😀", tokenOnly)))
        // With a picture both lengths go out: the picture line, not too long.
        assertEquals(
            listOf(ComposerCounterKind.PICTURE),
            kinds(shown("a".repeat(159) + "😀", tokenOnly, hasPicture = true))
        )
        assertEquals(
            listOf(ComposerCounterKind.PICTURE),
            kinds(shown("a".repeat(161), tokenOnly, hasPicture = true))
        )
    }

    @Test
    fun theHintCountsTheTrimmedTextThatIsSent() {
        assertEquals(
            listOf(ComposerCounterLine(ComposerCounterKind.CHARACTERS, chars = 160)),
            shown("a".repeat(160) + "\n", tokenOnly)
        )
    }

    @Test
    fun aPictureBeingSentShowsThePictureLineUntilItEnds() {
        val open = ThreadUiState(draft = "a".repeat(200), peer = "9025550100", line = tokenOnly)
        val picking = reduceThreadUiState(open, ThreadUiEvent.PictureChanged(true))
        assertEquals(listOf(ComposerCounterKind.PICTURE), kinds(composerCounterLines(picking.composerHint, picking.hasPicture)))
        val ended = reduceThreadUiState(picking, ThreadUiEvent.PictureChanged(false))
        assertEquals(open, ended)
        assertEquals(listOf(ComposerCounterKind.TOO_LONG), kinds(shown("a".repeat(2049), both, hasPicture = true)))
        // Carrier thread: no provider line, the picture leaves as MMS.
        assertEquals(listOf(ComposerCounterKind.PICTURE), kinds(shown("a".repeat(200), line = null, hasPicture = true)))
    }
}
