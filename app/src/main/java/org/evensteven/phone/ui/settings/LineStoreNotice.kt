package org.evensteven.phone.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.data.LineStoreState
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.ui.components.ClosedStoreNotice
import org.evensteven.phone.ui.components.StartFresh

/** Shown in the line list while the saved lines cannot be opened: an empty list alone would hide a failure. */
@Composable
fun LineStoreNotice(app: EvenStevenApp) {
    val state by app.sipAccountRepository.storeState.collectAsState()
    if (state == LineStoreState.OK) return
    // The lines are back or new ones are possible: the same steps as after saving a line.
    fun connect() {
        val accounts = app.sipAccountRepository.getAccounts()
        if (accounts.any { it.enabled }) SipForegroundService.start(app)
        app.callCoordinator.syncSipAccounts(accounts)
    }
    val lost = state == LineStoreState.LOST
    ClosedStoreNotice(
        R.string.lines_store_closed,
        hint = R.string.lines_store_restart_hint.takeUnless { lost },
        onRetry = { if (app.sipAccountRepository.retry()) connect() },
        startFresh = StartFresh(R.string.lines_store_start_fresh, R.string.lines_store_fresh_warning) {
            if (app.sipAccountRepository.startFresh()) connect()
        }.takeIf { lost },
    )
}
