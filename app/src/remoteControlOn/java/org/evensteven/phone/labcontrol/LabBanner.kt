package org.evensteven.phone.labcontrol

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.evensteven.phone.remote.RemoteControlIndicatorBanner

/**
 * Switch-on variant: the remote-control indicator banner, rendered only
 * while a session is active; tapping it ends the session and
 * turns the permission off, like the Settings switch.
 */
@Composable
fun LabBanner() {
    val manager = LabControlHolder.manager ?: return
    val state by manager.state.collectAsState()
    RemoteControlIndicatorBanner(
        state = state,
        onTapToEnd = { LabControl.turnOff() },
    )
}
