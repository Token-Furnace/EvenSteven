package org.evensteven.phone.ui.incall

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import org.evensteven.phone.R
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.NearCaptions
import org.evensteven.phone.model.NoCaptionsReason
import org.evensteven.phone.service.CaptionHeat

/**
 * #834 (DESIGN-C 2.2-2.5): the in-call captions region.
 *
 * A self-contained composable inserted into the in-call deck; a new caption
 * word recomposes only this region. [captions] is the coordinator-owned
 * [LiveCaptions] snapshot for the primary call. Null means captions are OFF
 * for this call and the region composes nothing at all (no placeholder, no
 * accessibility node), unless [noCaptions] has a reason to show.
 *
 * Privacy: the keyguard mask is a UI input observed here, not coordinator
 * state - while locked the region renders only
 * [R.string.captions_locked_placeholder] and the caption list is never
 * composed, so no caption text or speaker label can reach the UI tree.
 */
@Composable
internal fun InCallCaptions(
    captions: LiveCaptions?,
    modifier: Modifier = Modifier,
    /**
     * Test seam: pins the keyguard mask state. Null (production) observes the
     * real KeyguardManager; instrumented tests cannot lock the device, so they
     * pass true/false while the host reducer test covers the real logic.
     */
    lockedOverride: Boolean? = null,
    /** What happens to the user's own side in this call. */
    near: NearCaptions = NearCaptions.LIVE,
    listMaxHeight: Dp = 120.dp,
    /** Why this call has no captions (#1302). */
    noCaptions: NoCaptionsReason? = null,
    /** CPU route (#834): null = kept as always; false = not kept unless asked; true = asked. */
    transcriptSave: Boolean? = null,
    onSaveTranscript: () -> Unit = {},
    /** CPU route (#834): what the temperature has switched off; shown also without words. */
    heat: CaptionHeat = CaptionHeat.NONE,
) {
    if (captions == null && noCaptions == null && heat == CaptionHeat.NONE) return
    val observedLocked = rememberKeyguardLocked()
    val locked = lockedOverride ?: observedLocked
    val ui = InCallCaptionsLogic.reduce(captions, locked, noCaptions)
    CaptionRegion(
        ui = ui, near = near, modifier = modifier, listMaxHeight = listMaxHeight,
        transcriptSave = transcriptSave.takeIf { captions != null || heat != CaptionHeat.NONE },
        onSaveTranscript = onSaveTranscript, heat = heat,
    )
}

@Composable
private fun CaptionRegion(
    ui: CaptionsUiState,
    near: NearCaptions,
    modifier: Modifier,
    listMaxHeight: Dp,
    transcriptSave: Boolean?,
    onSaveTranscript: () -> Unit,
    heat: CaptionHeat,
) {
    if (!ui.visible && heat == CaptionHeat.NONE) return
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("incall_captions_region"),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            if (ui.locked) {
                Text(
                    text = stringResource(R.string.captions_locked_placeholder),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("incall_captions_locked"),
                )
                return@Column
            }
            // Without an engine there are no words to miss; the failure banner (#833) needs the height.
            if (!ui.unavailable) {
                Text(
                    text = stringResource(R.string.captions_experimental),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("incall_captions_experimental"),
                )
            }
            val heatText = when (heat) {
                CaptionHeat.NONE -> null
                CaptionHeat.OTHER_ONLY -> stringResource(R.string.captions_heat_other_only)
                CaptionHeat.PAUSED -> stringResource(R.string.captions_heat_paused)
            }
            if (heatText != null) {
                Text(
                    text = heatText,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 4.dp).testTag("incall_captions_heat"),
                )
            }
            val nearText = when (near) {
                // The heat line already says whose words are captioned.
                NearCaptions.LIVE -> null
                NearCaptions.NONE -> stringResource(R.string.captions_only_other)
            }
            if (nearText != null && !ui.unavailable && heat == CaptionHeat.NONE) {
                Text(
                    text = nearText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("incall_captions_near_status"),
                )
            }
            if (ui.paused) {
                // Exact English source string; sticky until the decoder resumes.
                Text(
                    text = stringResource(R.string.captions_paused_cant_keep_up),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp)
                        .testTag("incall_captions_paused"),
                )
            }
            ui.pausedSide?.let { side ->
                // Same speaker name as the caption lines, so the user knows whose words are missing.
                val speaker = stringResource(
                    if (side == CaptionDirection.NEAR) R.string.captions_speaker_near
                    else R.string.captions_speaker_far
                )
                Text(
                    text = stringResource(
                        R.string.captions_speaker_line,
                        speaker,
                        stringResource(R.string.captions_paused_cant_keep_up),
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp)
                        .testTag("incall_captions_paused_side"),
                )
            }
            if (ui.paused || ui.pausedSide != null) {
                Text(
                    text = stringResource(R.string.captions_restart),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(bottom = 4.dp)
                        .testTag("incall_captions_restart"),
                )
            }
            if (ui.unavailable) {
                // Not "paused": nothing is going to resume in this call.
                Text(
                    text = stringResource(
                        when (ui.noCaptions) {
                            NoCaptionsReason.USED_BY_HELD_CALL -> R.string.captions_in_use_by_held_call
                            NoCaptionsReason.NONE_THIS_CALL -> R.string.captions_none_this_call
                            NoCaptionsReason.NO_ENGINE, null -> R.string.captions_no_engine
                        }
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp)
                        .testTag("incall_captions_unavailable"),
                )
            }
            if (transcriptSave != null) TranscriptSaveRow(asked = transcriptSave, onSave = onSaveTranscript)
            CaptionList(ui, listMaxHeight)
        }
    }
}

/** Above the words, so it stays in reach while they scroll. */
@Composable
private fun TranscriptSaveRow(asked: Boolean, onSave: () -> Unit) {
    if (asked) {
        Text(
            text = stringResource(R.string.captions_transcript_will_be_saved),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp).testTag("incall_captions_save_asked"),
        )
    } else {
        TextButton(onClick = onSave, modifier = Modifier.testTag("incall_captions_save")) {
            Text(stringResource(R.string.captions_save_transcript))
        }
    }
}

@Composable
private fun CaptionList(ui: CaptionsUiState, maxHeight: Dp) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var pinned by remember { mutableStateOf(true) }
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            last == null || (last.index == info.totalItemsCount - 1 &&
                last.offset + last.size <= info.viewportEndOffset)
        }
    }
    var following by remember { mutableIntStateOf(0) }
    val userScrolls = listState.isScrollInProgress && following == 0
    // Backscroll never fights the user: scrolling away unpins, returning re-pins. New text also moves the end away, that is no scroll.
    LaunchedEffect(atBottom, userScrolls) {
        pinned = InCallCaptionsLogic.pinAfterScroll(pinned, atBottom, userScrolls)
    }
    LaunchedEffect(ui.lines) {
        if (ui.lines.isEmpty()) return@LaunchedEffect
        pinned = InCallCaptionsLogic.pinAfterNewFinal(pinned, atBottom)
        if (InCallCaptionsLogic.shouldAutoScroll(pinned) && !userScrolls) {
            following++
            try {
                listState.scrollToEnd(ui.lines.lastIndex)
            } finally {
                following--
            }
        }
    }
    Box {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .testTag("incall_captions_list"),
        ) {
            items(ui.lines, key = { it.id }) { line ->
                CaptionLineItem(line = line, stale = ui.stale)
            }
        }
        if (InCallCaptionsLogic.showJumpToLive(pinned) && ui.lines.isNotEmpty()) {
            TextButton(
                onClick = {
                    pinned = true
                    scope.launch { listState.scrollToEnd(ui.lines.lastIndex) }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .testTag("incall_captions_jump"),
            ) {
                Text(stringResource(R.string.captions_jump_to_live))
            }
        }
    }
}

/** Ends at the last word, also when the last line is taller than the list. */
private suspend fun LazyListState.scrollToEnd(lastIndex: Int) {
    animateScrollToItem(lastIndex)
    scrollBy(100_000f)
}

@Composable
private fun CaptionLineItem(line: CaptionLine, stale: Boolean) {
    val alpha = if (stale) 0.6f else 1f
    if (line.isGap) {
        val gapDescription = stringResource(R.string.captions_gap_description)
        Text(
            text = stringResource(R.string.captions_gap),
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
                .semantics { contentDescription = gapDescription }
                .testTag("incall_captions_gap"),
        )
        return
    }
    val speaker = stringResource(
        if (line.direction == CaptionDirection.NEAR) R.string.captions_speaker_near
        else R.string.captions_speaker_far
    )
    val spoken = stringResource(R.string.captions_speaker_line, speaker, line.text)
    Text(
        text = spoken,
        style = MaterialTheme.typography.bodyMedium,
        fontStyle = if (line.isPartial) FontStyle.Italic else FontStyle.Normal,
        fontWeight = if (line.isPartial) FontWeight.Light else FontWeight.Normal,
        color = MaterialTheme.colorScheme.onSurface.copy(
            alpha = if (line.isPartial) alpha * 0.75f else alpha
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp)
            .semantics { contentDescription = spoken }
            .testTag(if (line.isPartial) "incall_captions_partial" else "incall_captions_final"),
    )
}

/**
 * Observes [KeyguardManager.isKeyguardLocked] with an initial read plus
 * [Intent.ACTION_USER_PRESENT] / screen on-off updates (same receiver style as
 * EvenStevenApp's screen-off receiver).
 */
@Composable
internal fun rememberKeyguardLocked(): Boolean {
    val context = LocalContext.current
    val keyguard = remember(context) {
        context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    }
    var locked by remember { mutableStateOf(keyguard?.isKeyguardLocked == true) }
    DisposableEffect(context, keyguard) {
        if (keyguard == null) return@DisposableEffect onDispose {}
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                locked = keyguard.isKeyguardLocked
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    return locked
}
