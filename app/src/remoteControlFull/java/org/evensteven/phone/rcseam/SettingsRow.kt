package org.evensteven.phone.rcseam

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.collectAsState
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.ui.seam.RemoteControlKillSwitch
import org.evensteven.phone.ui.seam.RemoteControlSessionSeam
import org.evensteven.phone.ui.settings.SettingsSectionHeader
import org.evensteven.phone.ui.settings.SettingsSwitchRow

// #remote-removal lab full source set: the remote-control settings row renders
// exactly as before. The Play stub (src/remoteControlStub) renders nothing, so
// the row is hidden in Play builds by the same gate while lab keeps it.
fun LazyListScope.rcSettingsRow(
    sessionSeam: RemoteControlSessionSeam,
    killSwitch: RemoteControlKillSwitch,
    app: EvenStevenApp,
) {
    item(key = "remote_control", contentType = "settings_block") {
        val context: Context = LocalContext.current
        val rcState by sessionSeam.indicatorState.collectAsState()
        val pairedKeyCount = remember {
            runCatching { app.remoteControlKeyStore.listKeys().size }
                .getOrDefault(0)
        }
        Column {
            SettingsSectionHeader(
                title = stringResource(R.string.remote_control_settings_title)
            )
            SettingsSwitchRow(
                title = stringResource(R.string.remote_control_settings_title),
                subtitle = stringResource(R.string.remote_control_settings_subtitle),
                checked = rcState.isEnabled,
                onCheckedChange = { enabled ->
                    if (enabled) {
                        sessionSeam.enable()
                        killSwitch.optIn(context)
                    } else {
                        sessionSeam.stopAll()
                        killSwitch.optOut()
                    }
                },
                testTag = "remote_control_enabled"
            )
            Text(
                text = stringResource(R.string.remote_control_paired_keys, pairedKeyCount),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
