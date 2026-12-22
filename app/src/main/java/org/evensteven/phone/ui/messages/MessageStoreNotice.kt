package org.evensteven.phone.ui.messages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import org.evensteven.phone.R
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.messaging.VoipMessageStoreState
import org.evensteven.phone.ui.components.ClosedStoreNotice
import org.evensteven.phone.ui.components.StartFresh

/** The Messages tab, below a notice when stored texts cannot be shown: an empty list alone would hide a failure. */
@Composable
fun WithMessageStoreNotice(repository: VoipMessageRepository, content: @Composable () -> Unit) {
    val state by repository.storeState.collectAsState()
    val keyLost by repository.keyLost.collectAsState()
    val oldPending by repository.legacyImportPending.collectAsState()
    val startFresh = StartFresh(R.string.msg_store_start_fresh, R.string.msg_store_fresh_warning) { repository.resetQuarantined() }
    Column(Modifier.fillMaxSize()) {
        when {
            state == VoipMessageStoreState.QUARANTINED ->
                ClosedStoreNotice(R.string.msg_store_closed, onRetry = repository::retry, startFresh = startFresh)
            state == VoipMessageStoreState.UNAVAILABLE ->
                ClosedStoreNotice(
                    R.string.msg_store_closed,
                    hint = R.string.msg_store_restart_hint.takeUnless { keyLost },
                    onRetry = repository::retry,
                    startFresh = startFresh.takeIf { keyLost },
                )
            oldPending ->
                ClosedStoreNotice(R.string.msg_store_old_pending, onRetry = repository::retry)
        }
        Box(Modifier.weight(1f)) { content() }
    }
}
