package org.evensteven.phone.voicemail

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import org.evensteven.phone.service.filetranscription.TimedWord

/** Where each word lies in the shown text, which is the words joined by one space. */
internal fun wordRanges(words: List<TimedWord>): List<IntRange> {
    var at = 0
    return words.map { word -> (at until at + word.text.length).also { at += word.text.length + 1 } }
}

/** The word at [offset] of the text; a tap on the space after a word means that word. */
internal fun wordAt(ranges: List<IntRange>, offset: Int): Int? =
    ranges.indexOfLast { it.first <= offset }.takeIf { it >= 0 && offset <= ranges[it].last + 1 }

/** The word being spoken at [positionMs]; null before the first one and when times are unknown. */
internal fun wordSpoken(words: List<TimedWord>, positionMs: Int): Int? =
    words.indexOfLast { it.atMs in 0..positionMs }.takeIf { it >= 0 }

/** Speech models put a word a little late, and people want to hear its beginning. */
internal fun playFrom(word: TimedWord): Int = (word.atMs - LEAD_MS).coerceAtLeast(0)

/**
 * The text of a message. A tap on a word plays from there; a phone number is a link that only opens the
 * dialpad; a long press selects. The word being spoken is marked while [positionMs] is not null.
 */
@Composable
internal fun TranscriptText(
    words: List<TimedWord>,
    positionMs: Int?,
    onWord: (TimedWord) -> Unit,
    onNumber: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ranges = remember(words) { wordRanges(words) }
    val numbers = remember(words) { spokenNumbers(words.map { it.text }) }
    val spoken = positionMs?.let { wordSpoken(words, it) }
    val mark = SpanStyle(background = MaterialTheme.colorScheme.primaryContainer, color = MaterialTheme.colorScheme.onPrimaryContainer)
    val link = TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    val tapNumber by rememberUpdatedState(onNumber)
    val tapWord by rememberUpdatedState(onWord)
    val text = remember(words, spoken, mark, link) {
        buildAnnotatedString {
            append(words.joinToString(" ") { it.text })
            numbers.forEach { n ->
                addLink(
                    LinkAnnotation.Clickable("number", link) { tapNumber(n.digits) },
                    ranges[n.firstWord].first, ranges[n.lastWord].last + 1,
                )
            }
            spoken?.let { addStyle(mark, ranges[it].first, ranges[it].last + 1) }
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    SelectionContainer(modifier) {
        Text(
            text,
            Modifier.testTag("vvm_transcript").pointerInput(words) {
                // Watches without taking the touch, so that a long press still selects and a swipe still turns the page.
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                    if (up.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) return@awaitEachGesture
                    val shown = layout ?: return@awaitEachGesture
                    if (up.position.y > shown.size.height) return@awaitEachGesture
                    val word = wordAt(ranges, shown.getOffsetForPosition(up.position)) ?: return@awaitEachGesture
                    if (numbers.none { word in it.firstWord..it.lastWord } && words[word].atMs >= 0) tapWord(words[word])
                }
            },
            style = MaterialTheme.typography.bodyLarge,
            onTextLayout = { layout = it },
        )
    }
}

private const val LEAD_MS = 400
