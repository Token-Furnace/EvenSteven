package org.evensteven.phone.labcontrol

import androidx.compose.runtime.Composable
import org.evensteven.phone.remote.RegisterRemoteControlHost

/**
 * Switch-on variant: registers the enclosing composition as the
 * remote-control seen/act host for its lifetime (former call sites in
 * MainActivity, InCallActivity/InCallScreen, the dialpad sheet and the
 * settings sheet).
 */
@Composable
fun RegisterLabHost(
    activityName: String,
    activeTab: () -> String?,
    openDialogs: () -> List<String>,
) {
    RegisterRemoteControlHost(
        activityName = activityName,
        activeTab = activeTab,
        openDialogs = openDialogs,
    )
}
