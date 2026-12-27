package org.evensteven.phone.labcontrol

import androidx.compose.runtime.Composable

/**
 * Switch-off variant: no host is ever registered. Kept so the shared
 * call sites compile unchanged in both variants.
 */
@Composable
fun RegisterLabHost(
    activityName: String,
    activeTab: () -> String?,
    openDialogs: () -> List<String>,
) = Unit
