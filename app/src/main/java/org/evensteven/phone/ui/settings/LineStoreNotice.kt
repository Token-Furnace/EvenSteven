package org.evensteven.phone.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import org.evensteven.phone.R
import org.evensteven.phone.ui.components.ClosedStoreNotice
import org.evensteven.phone.ui.components.StartFresh
import org.evensteven.phone.ui.seam.CallCoordinatorSeam
import org.evensteven.phone.ui.seam.ForegroundServiceStarter
import org.evensteven.phone.ui.seam.SipAccountSeam

/** Shown in the line list while the saved lines cannot be opened: an empty list alone would hide a failure. */
@Composable
fun LineStoreNotice(sipAccounts: SipAccountSeam, coordinator: CallCoordinatorSeam, foregroundStarter: ForegroundServiceStarter) {
    val context = LocalContext.current.applicationContext
    val closed by sipAccounts.storeClosed.collectAsState()
    if (!closed) return
    // The lines are back or new ones are possible: the same steps as after saving a line.
    fun connect() {
        val accounts = sipAccounts.getAccounts()
        if (accounts.any { it.enabled }) foregroundStarter.startSipForegroundService(context)
        coordinator.syncSipAccounts(accounts)
    }
    val lost by sipAccounts.storeLost.collectAsState()
    ClosedStoreNotice(
        R.string.lines_store_closed,
        hint = R.string.lines_store_restart_hint.takeUnless { lost },
        onRetry = { if (sipAccounts.retry()) connect() },
        startFresh = StartFresh(R.string.lines_store_start_fresh, R.string.lines_store_fresh_warning) {
            if (sipAccounts.startFresh()) connect()
        }.takeIf { lost },
    )
}
