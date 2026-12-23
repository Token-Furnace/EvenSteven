package org.evensteven.phone.labcontrol

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R
import org.evensteven.phone.remote.RemoteControlIntegration
import org.evensteven.phone.ui.settings.SettingsSectionHeader
import org.evensteven.phone.ui.settings.SettingsSwitchRow

/**
 * Debug/lab variant: the remote-control settings block (kill switch +
 * paired-key count), formerly inline in LinesAndSettingsSheet. Off ends
 * any active session immediately (banner tap does the same); opt-in also
 * arms the listener via the provisioning marker. Pairing itself is via
 * adb-provisioned keys (scripts/es-remote pair, debuggable builds only).
 */
@Composable
fun LabSettingsBlock() {
    val manager = LabControlHolder.manager ?: return
    val context = LocalContext.current
    val rcState by manager.state.collectAsState()
    val pairedKeyCount = remember {
        runCatching { LabControlHolder.keyStore?.listKeys()?.size ?: 0 }
            .getOrDefault(0)
    }
    Column {
        SettingsSectionHeader(
            title = stringResource(R.string.remote_control_settings_title),
        )
        SettingsSwitchRow(
            title = stringResource(R.string.remote_control_settings_title),
            subtitle = stringResource(R.string.remote_control_settings_subtitle),
            checked = rcState.isEnabled,
            onCheckedChange = { enabled ->
                if (enabled) {
                    manager.enable()
                    // Settings opt-in also arms the listener (marker file
                    // = foreground-service keep-alive).
                    runCatching {
                        RemoteControlIntegration.writeEnabledMarker(context)
                        RemoteControlIntegration.startServer(context)
                    }
                } else {
                    manager.stopAll()
                    runCatching {
                        RemoteControlIntegration.enabledMarker(context).delete()
                    }
                }
            },
            testTag = "remote_control_enabled",
        )
        Text(
            text = stringResource(R.string.remote_control_paired_keys, pairedKeyCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
