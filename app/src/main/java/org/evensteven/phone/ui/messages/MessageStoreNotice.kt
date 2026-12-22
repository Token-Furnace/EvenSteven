package org.evensteven.phone.ui.messages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.messaging.VoipMessageStoreState

/** The Messages tab, below a notice when stored texts cannot be shown: an empty list alone would hide a failure. */
@Composable
fun WithMessageStoreNotice(repository: VoipMessageRepository, content: @Composable () -> Unit) {
    val state by repository.storeState.collectAsState()
    val oldPending by repository.legacyImportPending.collectAsState()
    Column(Modifier.fillMaxSize()) {
        when {
            state == VoipMessageStoreState.QUARANTINED ->
                Notice(R.string.msg_store_closed, R.string.msg_store_start_fresh) { repository.resetQuarantined() }
            state == VoipMessageStoreState.UNAVAILABLE ->
                Notice(R.string.msg_store_closed, R.string.retry_button) { repository.retryOpen() }
            oldPending ->
                Notice(R.string.msg_store_old_pending, R.string.retry_button) { repository.retryLegacyImport() }
        }
        Box(Modifier.weight(1f)) { content() }
    }
}

@Composable
private fun Notice(text: Int, action: Int, onAction: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(text), Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp))
        TextButton(onClick = onAction, modifier = Modifier.padding(horizontal = 4.dp)) { Text(stringResource(action)) }
    }
}
