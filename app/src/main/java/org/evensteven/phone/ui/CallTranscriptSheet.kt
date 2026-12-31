package org.evensteven.phone.ui

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.ui.incall.formatDuration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Loading state of the transcript read: [done] false while the IO read runs. */
private data class TranscriptLoad(
    val done: Boolean,
    val transcript: ClosedTranscript?,
)

/**
 * #834 (DESIGN-C 3.4): transcript viewer for one call, opened from the call
 * details surface. Segments render in persisted display order `(t_ms, seq)`;
 * GAP rows are centered `[gap]` dividers with their direction label (both
 * directions interleave here), and the engine/RTF metadata footer comes from
 * the per-call header row.
 *
 * [loadTranscript] runs on [Dispatchers.IO] - the repository read is
 * synchronous SQLite (same contract as its label read).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallTranscriptSheet(
    record: UnifiedCallRecord,
    onDismiss: () -> Unit,
    /** Write-up of the user's own side; a change reads the transcript again. */
    nearWriteUp: NearWriteUp = NearWriteUp.NONE,
    loadTranscript: (Long) -> ClosedTranscript?,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val dateFormat = remember(context) {
        val pattern = if (DateFormat.is24HourFormat(context)) "dd MMM, HH:mm" else "dd MMM, h:mm a"
        SimpleDateFormat(pattern, Locale.getDefault())
    }
    val localDbId = record.localDbId
    val loaded by produceState<TranscriptLoad>(
        initialValue = TranscriptLoad(done = false, transcript = null),
        key1 = localDbId,
        key2 = nearWriteUp,
    ) {
        value = TranscriptLoad(
            done = true,
            transcript = withContext(Dispatchers.IO) { localDbId?.let(loadTranscript) },
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
        ) {
            Text(
                text = stringResource(R.string.transcript_sheet_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = record.remoteName.ifBlank { record.remoteNumber }
                    .ifBlank { stringResource(R.string.history_unknown) },
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    R.string.line_status_format,
                    record.lineLabel,
                    dateFormat.format(Date(record.timestampMs)),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (record.durationSec > 0) {
                Text(
                    text = stringResource(R.string.duration_seconds_short, record.durationSec),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
            Spacer(Modifier.height(10.dp))

            val transcript = loaded.transcript
            NearWriteUpStatus(nearWriteUp)
            if (transcript != null) TranscriptBody(transcript)
            when {
                transcript?.segments?.isNotEmpty() == true -> Unit
                // "No transcript" would contradict "still being written up".
                loaded.done && nearWriteUp != NearWriteUp.PENDING -> Text(
                    text = stringResource(R.string.transcript_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("transcript_empty"),
                )
                else -> Unit // read in flight; the sheet is transient
            }
        }
    }
}

@Composable
private fun NearWriteUpStatus(nearWriteUp: NearWriteUp) {
    val text = when (nearWriteUp) {
        NearWriteUp.PENDING -> stringResource(R.string.transcript_near_pending)
        NearWriteUp.FAILED -> stringResource(R.string.transcript_near_failed)
        NearWriteUp.NONE, NearWriteUp.DONE -> return
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (nearWriteUp == NearWriteUp.FAILED) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp).testTag("transcript_near_write_up"),
    )
}

@Composable
private fun TranscriptBody(transcript: ClosedTranscript) {
    Text(
        text = stringResource(R.string.captions_experimental),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("transcript_experimental"),
    )
    Text(
        text = engineLine(transcript),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.testTag("transcript_engine"),
    )
    transcript.meta.rtfSummary?.let { rtf ->
        // Numeric summary only, never transcript text (DESIGN-C 3.1).
        Text(
            text = stringResource(R.string.transcript_rtf_line, rtf),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Spacer(Modifier.height(8.dp))
    // Persisted order is authoritative (#609 lesson): wall time never reorders.
    transcript.segments
        .sortedWith(compareBy({ it.tMs }, { it.seq }))
        .forEach { segment -> TranscriptRow(segment) }
}

@Composable
private fun TranscriptRow(segment: CaptionSegment) {
    val speaker = stringResource(
        if (segment.direction == CaptionDirection.NEAR) R.string.captions_speaker_near
        else R.string.captions_speaker_far
    )
    if (segment.kind == CaptionKind.GAP) {
        val gapDescription = stringResource(
            R.string.captions_speaker_line,
            speaker,
            stringResource(R.string.captions_gap_description),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HorizontalDivider(Modifier.weight(1f))
            Text(
                text = stringResource(
                    R.string.transcript_speaker_stamp,
                    stringResource(R.string.captions_gap),
                    speaker,
                ),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .semantics { contentDescription = gapDescription }
                    .testTag("transcript_gap"),
            )
            HorizontalDivider(Modifier.weight(1f))
        }
        return
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            text = stringResource(
                R.string.transcript_speaker_stamp,
                speaker,
                formatDuration(segment.tMs / 1000),
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = segment.text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("transcript_final"),
        )
    }
}

/**
 * Engine line: the actually bound engine, with the requested one named when it
 * fell back. Never claims a mode the metadata did not record (DESIGN-C 6.4).
 */
@Composable
private fun engineLine(transcript: ClosedTranscript): String {
    val meta = transcript.meta
    val actual = meta.actual
    val requested = meta.requested
    return when {
        actual == null -> stringResource(R.string.captions_engine_unavailable)
        // AUTO names no engine, so any engine is what was asked for.
        requested != null && requested != "AUTO" && requested != actual -> stringResource(
            R.string.transcript_engine_fallback_line,
            actual,
            requested,
        )
        else -> stringResource(R.string.transcript_engine_line, actual)
    }
}
