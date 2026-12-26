package org.evensteven.phone.labcontrol

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R
import org.evensteven.phone.ui.settings.SettingsSectionHeader
import org.evensteven.phone.ui.settings.SettingsSwitchRow

/**
 * Switch-on variant: the remote-control settings block (switch + paired-key
 * count). The switch shows the permission, not the session, so it stays on
 * after an idle expiry. Off refuses at once, ends any session and closes the
 * listener. Pairing itself is via adb-provisioned keys (scripts/es-remote
 * pair, debuggable builds only).
 */
@Composable
fun LabSettingsBlock() {
    val permission = LabControlHolder.permission ?: return
    val context = LocalContext.current
    val allowed by permission.allowed.collectAsState()
    // `es-remote pair` may have written the marker since the last request.
    LaunchedEffect(permission) { permission.refresh() }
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
            checked = allowed,
            onCheckedChange = { on -> if (on) LabControl.allow(context) else LabControl.turnOff() },
            testTag = "remote_control_enabled",
        )
        Text(
            text = stringResource(R.string.remote_control_paired_keys, pairedKeyCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
