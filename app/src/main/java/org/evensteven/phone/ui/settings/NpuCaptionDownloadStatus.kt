package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R
import org.evensteven.phone.service.npucaption.NpuModelDownloader.Reason as NpuModelDownloaderReason
import org.evensteven.phone.service.npucaption.NpuModelProvisioner.State

/** True when the download finished and the model is being verified/unpacked. */
internal fun isReadyingPhase(state: State.Running): Boolean = state.readying

/**
 * Picks the status text for the running download row. The readying phase shows
 * a fixed placeholder (planner #834) instead of the 100% download text.
 */
internal fun npuDownloadStatusText(
    state: State.Running,
    gettingReady: String,
    progressText: String,
): String = if (isReadyingPhase(state)) gettingReady else progressText

/** Download progress or the reason it stopped; nothing while idle or ready. */
@Composable
internal fun NpuCaptionDownloadStatus(state: State, onCancel: () -> Unit, onRetry: () -> Unit) {
    when (state) {
        is State.Running -> Column(Modifier.fillMaxWidth()) {
            val fraction = state.doneBytes.toFloat() / state.totalBytes.coerceAtLeast(1L)
            Text(
                npuDownloadStatusText(
                    state = state,
                    gettingReady = stringResource(R.string.captions_download_getting_ready),
                    progressText = stringResource(
                        R.string.captions_download_progress,
                        (fraction * 100).toInt(),
                        (state.totalBytes / 1_000_000L).toInt(),
                    ),
                ),
                modifier = Modifier.testTag("settings_npu_download_progress"),
            )
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            TextButton(
                onClick = onCancel,
                modifier = Modifier.testTag("settings_npu_download_cancel"),
            ) { Text(stringResource(R.string.cancel)) }
        }
        is State.Failed -> Column(Modifier.fillMaxWidth()) {
            Text(
                stringResource(
                    when (state.reason) {
                        NpuModelDownloaderReason.NETWORK -> R.string.captions_download_failed_network
                        NpuModelDownloaderReason.NO_SPACE -> R.string.captions_download_failed_space
                        else -> R.string.captions_download_failed_file
                    }
                ),
                modifier = Modifier.testTag("settings_npu_download_error"),
            )
            TextButton(
                onClick = onRetry,
                modifier = Modifier.testTag("settings_npu_download_retry"),
            ) { Text(stringResource(R.string.captions_engine_download_model)) }
        }
        State.Idle, is State.Ready -> Unit
    }
}
