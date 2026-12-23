package org.evensteven.phone.ui.captions

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.evensteven.phone.R
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.WriteUpFailure
import org.evensteven.phone.model.WriteUpInfo
import org.evensteven.phone.model.WriteUpWait

private const val WAIT_REFRESH_MS = 3_000L

/** Why the text is not there yet (#834), asked again every few seconds while on screen. */
@Composable
internal fun WriteUpWaitLine(waitReason: () -> WriteUpWait) {
    val ask by rememberUpdatedState(waitReason)
    val wait by produceState(WriteUpWait.NONE) {
        while (true) {
            value = ask()
            delay(WAIT_REFRESH_MS)
        }
    }
    val text = when (wait) {
        WriteUpWait.NONE -> return
        WriteUpWait.IN_CALL -> R.string.write_up_wait_call
        WriteUpWait.HOT -> R.string.write_up_wait_hot
        WriteUpWait.BATTERY_LOW -> R.string.write_up_wait_battery
    }
    Text(
        stringResource(text),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("write_up_wait"),
    )
}

/**
 * The recorded side of one saved call (#834): waiting, with a way to delete the
 * recording instead, or failed, with the reason. Nothing when there is nothing to say.
 */
@Composable
internal fun WriteUpStatus(info: WriteUpInfo, waitReason: () -> WriteUpWait, onCancel: () -> Unit) {
    val mine = info.side == CaptionDirection.NEAR
    var confirmOpen by rememberSaveable { mutableStateOf(false) }
    if (info.state != NearWriteUp.PENDING && info.state != NearWriteUp.FAILED) return
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp).testTag("transcript_near_write_up")) {
        if (info.state == NearWriteUp.PENDING) {
            Text(
                stringResource(if (mine) R.string.transcript_pending_mine else R.string.transcript_pending_theirs),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            WriteUpWaitLine(waitReason)
            TextButton(
                onClick = { confirmOpen = true },
                modifier = Modifier.testTag("transcript_write_up_cancel"),
            ) { Text(stringResource(R.string.write_up_cancel)) }
        } else {
            val reason = when (info.failure) {
                WriteUpFailure.NO_MODEL -> R.string.write_up_failed_no_model
                WriteUpFailure.ENGINE_FAILED -> R.string.write_up_failed_engine
                WriteUpFailure.AUDIO_DAMAGED -> R.string.write_up_failed_damaged
                WriteUpFailure.KEY_LOST -> R.string.write_up_failed_key
                WriteUpFailure.TOO_OLD -> R.string.write_up_failed_old
                null -> null
            }
            listOfNotNull(
                if (mine) R.string.transcript_failed_mine else R.string.transcript_failed_theirs,
                reason,
                R.string.write_up_deleted,
            ).forEach {
                Text(
                    stringResource(it),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    if (confirmOpen && info.state == NearWriteUp.PENDING) {
        AlertDialog(
            onDismissRequest = { confirmOpen = false },
            modifier = Modifier.testTag("transcript_write_up_confirm"),
            title = { Text(stringResource(R.string.write_up_cancel_title)) },
            text = { Text(stringResource(R.string.write_up_cancel_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmOpen = false
                        onCancel()
                    },
                    modifier = Modifier.testTag("transcript_write_up_confirm_delete"),
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmOpen = false },
                    modifier = Modifier.testTag("transcript_write_up_confirm_keep"),
                ) { Text(stringResource(R.string.write_up_keep)) }
            },
        )
    }
}
