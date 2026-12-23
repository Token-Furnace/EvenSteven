package org.evensteven.phone.labcontrol

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.evensteven.phone.remote.RemoteControlIndicatorBanner

/**
 * Debug/lab variant: the remote-control indicator banner, rendered only
 * while a session is active; tapping it ends the session (former inline
 * call site in MainActivity's topBar).
 */
@Composable
fun LabBanner() {
    val manager = LabControlHolder.manager ?: return
    val state by manager.state.collectAsState()
    RemoteControlIndicatorBanner(
        state = state,
        onTapToEnd = { manager.stopAll() },
    )
}
