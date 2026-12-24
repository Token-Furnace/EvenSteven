package org.evensteven.phone.ui.messages

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R

/**
 * Composer row: send error (when visible) plus draft field and send button.
 * Pure rendering of [ThreadUiState]; the wiring layer owns the actual send
 * and feeds the outcome back through the reducer.
 */
@Composable
fun MessageComposer(
    state: ThreadUiState,
    onDraftChanged: (String) -> Unit,
    onSend: () -> Unit,
    onRemovePicture: () -> Unit = {},
    gifStillNotice: String? = null
) {
    state.visibleSendError?.let { error ->
        Text(
            text = error,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(bottom = 6.dp)
        )
    }

    state.attachedPicture?.let { uri ->
        AttachedPicture(uri, removable = !state.sendingPicture, onRemove = onRemovePicture)
    }

    gifStillNotice?.let { notice ->
        Text(
            text = notice,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(bottom = 6.dp).testTag("messages_mms_gif_still_notice")
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            OutlinedTextField(
                value = state.draft,
                onValueChange = onDraftChanged,
                placeholder = { Text(stringResource(R.string.messages_input_hint)) },
                maxLines = 4,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth().testTag("messages_composer_field")
            )
            val composerHint = state.composerHint
            if (composerHint.show) {
                val separator = stringResource(R.string.display_separator_bullet)
                val lines = composerCounterLines(composerHint, state.hasPicture)
                var counterText = ""
                for (index in lines.indices) {
                    if (index > 0) counterText += separator
                    counterText += composerCounterLineText(lines[index])
                }
                Text(
                    text = counterText,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (composerHint.overLimit) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.testTag("messages_composer_counter")
                )
            }
        }
        IconButton(
            onClick = onSend,
            enabled = state.canSend,
            modifier = Modifier.testTag("messages_send_button")
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.Send,
                contentDescription = stringResource(R.string.messages_send),
                tint = if (state.canSend) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                }
            )
        }
    }
}

/** The picture waiting to be sent, with the way to take it off again (#974, #1106). One preview for every composer. */
@Composable
internal fun AttachedPicture(uri: String, removable: Boolean, onRemove: () -> Unit) {
    val context = LocalContext.current
    val image by produceState<ImageBitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) { decodeBoundedUri(context, Uri.parse(uri), maxSide = PREVIEW_PIXELS) }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(bottom = 6.dp).testTag("messages_attached_picture")
    ) {
        val shown = image
        if (shown != null) {
            Image(
                bitmap = shown,
                contentDescription = stringResource(R.string.messages_mms_picture_attached),
                modifier = Modifier.size(72.dp)
            )
        } else {
            Text(stringResource(R.string.messages_mms_picture_attached))
        }
        TextButton(
            onClick = onRemove,
            enabled = removable,
            modifier = Modifier.testTag("messages_remove_picture")
        ) { Text(stringResource(R.string.messages_mms_remove_picture)) }
    }
}

private const val PREVIEW_PIXELS = 256

@Composable
private fun composerCounterLineText(line: ComposerCounterLine): String = when (line.kind) {
    ComposerCounterKind.CHARACTERS ->
        stringResource(R.string.messages_composer_characters, line.chars)
    ComposerCounterKind.MULTIPLE_TEXTS -> pluralStringResource(
        R.plurals.messages_composer_multiple_texts,
        line.parts,
        line.chars,
        line.parts
    )
    ComposerCounterKind.SPECIAL_CHARACTERS ->
        stringResource(R.string.messages_composer_special_characters)
    ComposerCounterKind.BYTES -> stringResource(
        R.string.messages_composer_bytes,
        line.bytes,
        line.limitBytes
    )
    ComposerCounterKind.TOO_LONG ->
        stringResource(R.string.messages_composer_too_long)
    ComposerCounterKind.PICTURE ->
        stringResource(R.string.messages_composer_picture)
}
