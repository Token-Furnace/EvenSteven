package org.evensteven.phone.voicemail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.evensteven.phone.R

/** What a person can do with one open message. */
internal class VoicemailActions(
    /** From the given place; null continues, or starts at the beginning. */
    val play: (SavedVoicemail, fromMs: Int?) -> Unit,
    val pause: () -> Unit,
    val seek: (Int) -> Unit,
    val output: (VoicemailOutput) -> Unit,
    val dial: (String) -> Unit,
    val message: (String) -> Unit,
    val addContact: (String) -> Unit,
    val copy: (String) -> Unit,
    val shareText: (String) -> Unit,
    val shareRecording: (SavedVoicemail) -> Unit,
    val delete: (SavedVoicemail) -> Unit,
)

/**
 * One message with its whole text, and the others a swipe or an arrow away: to the left lies the newer
 * one, as in the list above. [open] names the message, not its place, so that a message arriving or going
 * meanwhile changes only the count. Turning the page stops the sound. Reading does not mark heard.
 */
@Composable
internal fun VoicemailDetailScreen(
    messages: List<SavedVoicemail>,
    open: String,
    onOpen: (String) -> Unit,
    onClose: () -> Unit,
    callers: Map<String, VoicemailCaller>,
    transcripts: Map<String, VoicemailTranscript>,
    playback: Playback,
    actions: VoicemailActions,
    modifier: Modifier = Modifier,
) {
    val index = messages.indexOfFirst { it.key == open }
    val pager = rememberPagerState(index.coerceAtLeast(0)) { messages.size }
    val scope = rememberCoroutineScope()
    val now by rememberUpdatedState(messages)
    val opened by rememberUpdatedState(open)
    // The list changed under the open message: stay with the message.
    LaunchedEffect(messages.map { it.key }) { if (index >= 0 && pager.settledPage != index) pager.scrollToPage(index) }
    LaunchedEffect(pager) {
        // The page settles a moment before the movement ends, so both are watched.
        snapshotFlow { pager.settledPage.takeUnless { pager.isScrollInProgress } }.distinctUntilChanged().collect { page ->
            val key = page?.let(now::getOrNull)?.key
            if (key != null && key != opened) onOpen(key)
        }
    }
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClose, Modifier.testTag("vvm_back")) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.spam_list_back))
            }
            Box(Modifier.weight(1f))
            fun turn(by: Int) = scope.launch { pager.animateScrollToPage(pager.settledPage + by) }
            IconButton({ turn(-1) }, Modifier.testTag("vvm_newer"), enabled = index > 0) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, stringResource(R.string.vvm_newer))
            }
            Text(stringResource(R.string.vvm_position, index + 1, messages.size), Modifier.testTag("vvm_position"))
            IconButton({ turn(1) }, Modifier.testTag("vvm_older"), enabled = index < messages.lastIndex) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, stringResource(R.string.vvm_older))
            }
        }
        HorizontalPager(pager, Modifier.weight(1f), key = { messages.getOrNull(it)?.uid ?: "gone $it" }) { page ->
            messages.getOrNull(page)?.let { message ->
                OpenMessage(
                    message,
                    message.caller?.let { callers[it] ?: VoicemailCaller(number = it) } ?: VoicemailCaller(),
                    message.audioFile?.let(transcripts::get),
                    playback,
                    actions,
                )
            }
        }
    }
}

@Composable
private fun OpenMessage(
    message: SavedVoicemail,
    caller: VoicemailCaller,
    transcript: VoicemailTranscript?,
    playback: Playback,
    actions: VoicemailActions,
) {
    val loaded = playback.key == message.key
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column {
            Text(
                caller.name ?: caller.number ?: stringResource(R.string.vvm_unknown_caller),
                Modifier.testTag("vvm_caller").semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
            )
            if (caller.name != null && caller.number != null) Text(caller.number, Modifier.testTag("vvm_number"))
            Text(messageFacts(message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        when (transcript?.status) {
            TranscriptStatus.MAKING -> Text(stringResource(R.string.vvm_transcript_making))
            TranscriptStatus.WAITING -> Text(stringResource(R.string.vvm_transcript_waiting))
            TranscriptStatus.NO_SPEECH -> Text(stringResource(R.string.vvm_transcript_none))
            TranscriptStatus.TEXT -> {
                TranscriptText(
                    transcript.words,
                    playback.positionMs.takeIf { loaded && playback.playing },
                    onWord = { actions.play(message, playFrom(it)) },
                    onNumber = actions.dial,
                )
                Text(
                    stringResource(R.string.vvm_transcript_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TranscriptStatus.FAILED, null -> Unit
        }
        if (message.audioFile == null) {
            Text(stringResource(R.string.vvm_no_audio))
        } else {
            PlayBar(message, playback, loaded, actions)
        }
        if (playback.failed == message.key) Text(stringResource(R.string.vvm_play_failed), color = MaterialTheme.colorScheme.error)
        MessageActions(message, caller, transcript?.takeIf { it.status == TranscriptStatus.TEXT }?.text, actions)
    }
}

@Composable
private fun PlayBar(message: SavedVoicemail, playback: Playback, loaded: Boolean, actions: VoicemailActions) {
    val length = if (loaded && playback.durationMs > 0) playback.durationMs else message.durationSeconds * 1000
    // While a finger moves the bar, it shows the finger and not the sound.
    var dragged by remember(message.key) { mutableStateOf<Int?>(null) }
    val at = dragged ?: if (loaded) playback.positionMs else 0
    val playing = loaded && playback.playing
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ if (playing) actions.pause() else actions.play(message, null) }, Modifier.testTag("vvm_play")) {
            Text(stringResource(if (playing) R.string.vvm_pause else R.string.vvm_play))
        }
        val progress = stringResource(R.string.vvm_progress)
        val spoken = "${clock(at)} / ${clock(length)}"
        Slider(
            value = at.toFloat().coerceIn(0f, length.toFloat()),
            onValueChange = { dragged = it.toInt() },
            onValueChangeFinished = {
                dragged?.let { if (loaded) actions.seek(it) else actions.play(message, it) }
                dragged = null
            },
            valueRange = 0f..length.coerceAtLeast(1).toFloat(),
            modifier = Modifier.weight(1f).testTag("vvm_progress").semantics { contentDescription = progress; stateDescription = spoken },
        )
        Text(spoken, Modifier.testTag("vvm_time"), style = MaterialTheme.typography.bodySmall)
    }
    var choosing by rememberSaveable { mutableStateOf(false) }
    if (playback.outputs.size > 1) {
        Box {
            OutlinedButton({ choosing = true }, Modifier.testTag("vvm_output")) {
                Text(stringResource(R.string.vvm_sound, stringResource(outputName(playback.output))))
            }
            DropdownMenu(choosing, { choosing = false }) {
                playback.outputs.forEach { output ->
                    DropdownMenuItem(
                        { Text(stringResource(outputName(output)), fontWeight = if (output == playback.output) FontWeight.Bold else null) },
                        { choosing = false; actions.output(output) },
                        Modifier.testTag("vvm_output_${output.name}"),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MessageActions(message: SavedVoicemail, caller: VoicemailCaller, text: String?, actions: VoicemailActions) {
    val number = message.caller
    var sharing by remember { mutableStateOf(false) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (number != null) {
            OutlinedButton({ actions.dial(number) }, Modifier.testTag("vvm_call_back")) { Text(stringResource(R.string.call_back)) }
            OutlinedButton({ actions.message(number) }, Modifier.testTag("vvm_send_text")) { Text(stringResource(R.string.contact_action_sms)) }
            if (caller.name == null) {
                OutlinedButton({ actions.addContact(number) }, Modifier.testTag("vvm_add_contact")) { Text(stringResource(R.string.contact_action_add)) }
            }
        }
        if (text != null) TextButton({ actions.copy(text) }, Modifier.testTag("vvm_copy")) { Text(stringResource(R.string.contact_action_copy)) }
        if (text != null || message.audioFile != null) {
            Box {
                TextButton({ if (text == null) actions.shareRecording(message) else sharing = true }, Modifier.testTag("vvm_share")) {
                    Text(stringResource(R.string.report_share))
                }
                DropdownMenu(sharing, { sharing = false }) {
                    DropdownMenuItem({ Text(stringResource(R.string.vvm_share_text)) }, { sharing = false; text?.let(actions.shareText) }, Modifier.testTag("vvm_share_text"))
                    if (message.audioFile != null) {
                        DropdownMenuItem({ Text(stringResource(R.string.vvm_share_recording)) }, { sharing = false; actions.shareRecording(message) }, Modifier.testTag("vvm_share_recording"))
                    }
                }
            }
        }
        TextButton({ actions.delete(message) }, Modifier.testTag("vvm_delete")) {
            Text(stringResource(R.string.vvm_delete), color = MaterialTheme.colorScheme.error)
        }
    }
}

internal fun clock(ms: Int): String = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

private fun outputName(output: VoicemailOutput): Int = when (output) {
    VoicemailOutput.EARPIECE -> R.string.audio_earpiece
    VoicemailOutput.SPEAKER -> R.string.audio_speaker
    VoicemailOutput.BLUETOOTH -> R.string.audio_bluetooth
    VoicemailOutput.HEADSET -> R.string.audio_headset
}
