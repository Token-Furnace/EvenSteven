package org.evensteven.phone.rcseam

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

// #remote-removal Play stub: the remote-control banner and seen-host
// registration render nothing in Play builds (feature absent); lab builds
// compile the real composables (SeamAliases delegates).
@Composable
fun RcIndicatorBanner(
    state: RcIndicatorState,
    onTapToEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
}

@Composable
fun RcHostRegister(
    activityName: String,
    activeTab: () -> String?,
    openDialogs: () -> List<String>,
) {
}
