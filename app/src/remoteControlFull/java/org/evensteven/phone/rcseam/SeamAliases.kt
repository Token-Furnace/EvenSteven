package org.evensteven.phone.rcseam

import androidx.compose.runtime.Composable

// #remote-removal seam shim (lab builds): consumers resolve these neutral
// symbols; classes typealias straight onto the real app-side remote-control
// classes in org.evensteven.phone.remote (bytecode unchanged), the two
// composable funs delegate to the real ones. The Play variant compiles the
// no-op replacements in src/remoteControlStub instead, so the Play dex
// carries no org/evensteven/phone/remote class at all.
typealias RcIntegration = org.evensteven.phone.remote.RemoteControlIntegration
typealias RcServer = org.evensteven.phone.remote.RemoteControlAppServer
internal typealias RcKeys = org.evensteven.phone.remote.RemoteControlKeyLoader
internal typealias RcStubHandler = org.evensteven.phone.remote.RemoteControlStubHandler
typealias RcSessionManager = org.evensteven.phone.remote.RemoteControlSessionManager
typealias RcKeyStore = org.evensteven.phone.remote.RemoteControlKeyStore
typealias RcRegistry = org.evensteven.phone.remote.RemoteControlRegistry
typealias RcDispatch = org.evensteven.phone.remote.RemoteControlDispatchContext

@Composable
fun RcHostRegister(
    activityName: String,
    activeTab: () -> String?,
    openDialogs: () -> List<String>,
) {
    org.evensteven.phone.remote.RegisterRemoteControlHost(activityName, activeTab, openDialogs)
}

@Composable
fun RcIndicatorBanner(
    state: org.evensteven.remotecontrol.RemoteControlSessionIndicatorState,
    onTapToEnd: () -> Unit,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
) {
    org.evensteven.phone.remote.RemoteControlIndicatorBanner(state, onTapToEnd, modifier)
}
