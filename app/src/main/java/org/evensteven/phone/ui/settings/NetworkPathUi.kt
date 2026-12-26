package org.evensteven.phone.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import org.evensteven.phone.R
import org.evensteven.phone.model.NetworkPath

@StringRes
internal fun networkPathLabel(path: NetworkPath): Int = when (path) {
    NetworkPath.DIRECT -> R.string.network_path_direct
    NetworkPath.TAILSCALE -> R.string.ts_embedded_title
    NetworkPath.SOCKS_TURN -> R.string.network_path_socks_turn
}

/** Issue #365: a new line starts on Tailscale when the built-in node is on. A stored line keeps its path. */
internal fun initialNetworkPath(saved: NetworkPath?, embeddedTailscaleEnabled: Boolean): NetworkPath =
    saved ?: if (embeddedTailscaleEnabled) NetworkPath.TAILSCALE else NetworkPath.DIRECT

@Composable
internal fun NetworkPathPicker(selected: NetworkPath, onSelect: (NetworkPath) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.network_path_label)
    val shown = stringResource(networkPathLabel(selected))
    Box(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = shown,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { Icon(Icons.Rounded.ArrowDropDown, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("sip_account_editor_network_path_field"),
        )
        Box(
            Modifier
                .matchParentSize()
                .clickable { open = true }
                .testTag("sip_account_editor_network_path")
                .semantics { contentDescription = "$label: $shown" }
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            NetworkPath.entries.forEach { path ->
                DropdownMenuItem(
                    text = { Text(stringResource(networkPathLabel(path))) },
                    onClick = {
                        onSelect(path)
                        open = false
                    },
                    modifier = Modifier.testTag("network_path_${path.name.lowercase()}"),
                )
            }
        }
    }
}

@Composable
internal fun NetworkPathWarning(@StringRes text: Int, tag: String, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = modifier.testTag(tag),
    )
}
