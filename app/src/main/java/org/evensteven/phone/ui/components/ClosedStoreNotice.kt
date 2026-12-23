package org.evensteven.phone.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.R

/** What "start fresh" is called and what the user must know before it runs. */
class StartFresh(val label: Int, val warning: Int, val run: () -> Unit)

/**
 * Says that stored data cannot be opened and offers the ways out (#851). [onRetry] and
 * [StartFresh.run] run off the main thread; starting fresh asks for confirmation first.
 */
@Composable
fun ClosedStoreNotice(text: Int, hint: Int? = null, onRetry: (() -> Unit)? = null, startFresh: StartFresh? = null) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    fun start(action: () -> Unit) {
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } finally {
                busy = false
            }
        }
    }
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(text), Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp))
        if (hint != null) Text(stringResource(hint), Modifier.padding(start = 16.dp, top = 4.dp, end = 16.dp))
        Row(Modifier.padding(horizontal = 4.dp)) {
            if (onRetry != null) {
                TextButton(
                    onClick = { start(onRetry) }, enabled = !busy, modifier = Modifier.testTag("closed_store_retry_button"),
                ) { Text(stringResource(R.string.retry_button)) }
            }
            if (startFresh != null) {
                TextButton(
                    onClick = { confirming = true }, enabled = !busy,
                    modifier = Modifier.testTag("closed_store_start_fresh_button"),
                ) { Text(stringResource(startFresh.label)) }
            }
        }
    }
    if (confirming && startFresh != null) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            text = { Text(stringResource(startFresh.warning)) },
            confirmButton = {
                TextButton(
                    onClick = { confirming = false; start(startFresh.run) },
                    modifier = Modifier.testTag("closed_store_confirm_button"),
                ) { Text(stringResource(startFresh.label)) }
            },
            dismissButton = { TextButton(
                    onClick = { confirming = false }, modifier = Modifier.testTag("closed_store_cancel_button"),
                ) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
