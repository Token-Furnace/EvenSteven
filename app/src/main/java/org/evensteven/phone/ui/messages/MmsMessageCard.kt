package org.evensteven.phone.ui.messages

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.smsprovider.InboundMmsTransferState

/** Longest shown side of an MMS picture; same cap as MessagePictures.MAX_SHOWN_PIXELS. */
private const val MAX_SHOWN_PIXELS = 1280

/**
 * One inbound MMS message card driven only by main's pure [MmsMessageUiState].
 *
 * The state owns every decision: [MmsMessageUiState.primaryAction] selects
 * Download now / Retry, [MmsMessageUiState.transferState] selects the status
 * copy, and [MmsMessageUiState.canOpenAttachment] /
 * [MmsMessageUiState.accessAvailable] gate whether content may be shown. The
 * card never downloads, opens a provider or touches the network: the
 * callbacks are the caller's wiring into [MmsMessageUiReducer] and the
 * transfer controller.
 *
 * The state carries no payload (only bounded
 * [org.evensteven.smsprovider.MmsPartPreview] metadata), so display content
 * is supplied by the caller: [text] is the body when present and [picture] is
 * one image part's bytes (for example `MmsTransferController.bytesForSequence`
 * for a READY image preview). Decoding is bounds-first, sampled to
 * [MAX_SHOWN_PIXELS] and done off the main thread.
 *
 * Not wired into the PR #570 MessagesConversation surface. The proof-flavor
 * card host ([MmsCardHost]) wires it for `mms:` threads only — registry-backed
 * and in-memory, proof flavor; release builds never render it.
 */
@Composable
fun MmsMessageCard(
    state: MmsMessageUiState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    text: String? = null,
    picture: ByteArray? = null,
) {
    // Dismissed means the caller already released temp storage; nothing to show.
    if (state.dismissed) return

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("mms_message_card"),
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (state.accessAvailable) {
                if (!text.isNullOrBlank()) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("mms_message_text"),
                    )
                }
                if (state.canOpenAttachment) {
                    BoundedMmsPicture(picture)
                }
            }
            MmsStatusText(state)
            MmsActionRow(state, onDownload, onCancel, onRetry, onDismiss)
        }
    }
}

/** One-line transfer status; READY needs none because content is shown instead. */
@Composable
private fun MmsStatusText(state: MmsMessageUiState) {
    val label = when {
        !state.accessAvailable -> R.string.messages_mms_access_unavailable
        state.transferState == InboundMmsTransferState.UNAVAILABLE ->
            R.string.messages_mms_access_unavailable
        state.transferState == InboundMmsTransferState.PENDING_DOWNLOAD ->
            R.string.messages_mms_picture_not_downloaded
        state.transferState == InboundMmsTransferState.DOWNLOADING ->
            R.string.messages_mms_downloading
        state.transferState == InboundMmsTransferState.FAILED ->
            R.string.messages_mms_download_failed
        else -> null
    } ?: return

    val isError = !state.accessAvailable ||
        state.transferState == InboundMmsTransferState.FAILED ||
        state.transferState == InboundMmsTransferState.UNAVAILABLE
    Text(
        text = stringResource(label),
        style = MaterialTheme.typography.bodySmall,
        color = if (isError) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier.testTag("mms_message_status"),
    )
}

/**
 * Actions exactly where the state supports them: Download now / Retry come
 * from [MmsMessageUiState.primaryAction], Cancel only while DOWNLOADING (the
 * transfer controller's cancelable state; the reducer itself has no Cancel
 * event), and Dismiss in every state (the reducer accepts Dismiss always).
 */
@Composable
private fun MmsActionRow(
    state: MmsMessageUiState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (state.primaryAction) {
            MmsMessagePrimaryAction.DOWNLOAD_NOW ->
                Button(onClick = onDownload) {
                    Text(stringResource(R.string.messages_mms_download))
                }
            MmsMessagePrimaryAction.RETRY ->
                Button(onClick = onRetry) {
                    Text(stringResource(R.string.retry_button))
                }
            null -> if (state.transferState == InboundMmsTransferState.DOWNLOADING) {
                OutlinedButton(onClick = onCancel) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
        OutlinedButton(onClick = onDismiss) {
            Text(stringResource(R.string.messages_mms_dismiss))
        }
    }
}

/** Decodes [bytes] bounded, off the main thread; nothing when there is no picture. */
@Composable
private fun BoundedMmsPicture(bytes: ByteArray?) {
    val picture by produceState<ImageBitmap?>(initialValue = null, key1 = bytes) {
        val data = bytes
        value = if (data == null) {
            null
        } else {
            withContext(Dispatchers.IO) { decodeBounded(data) }
        }
    }
    picture?.let {
        Image(
            bitmap = it,
            contentDescription = stringResource(
                R.string.messages_mms_picture_description,
                it.width,
                it.height,
            ),
            modifier = Modifier
                .widthIn(max = 240.dp)
                .testTag("mms_message_picture"),
        )
    }
}

/** Bounds-first bounded decode; mirrors MessagePictures.decodeBounded. */
private fun decodeBounded(bytes: ByteArray): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    val options = BitmapFactory.Options().apply {
        inSampleSize = sampleSize(bounds, MAX_SHOWN_PIXELS)
    }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
}.getOrNull()

/** Power-of-two sample keeping the longest side at or below [maxSide]. */
private fun sampleSize(bounds: BitmapFactory.Options, maxSide: Int): Int {
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
    return sample
}
