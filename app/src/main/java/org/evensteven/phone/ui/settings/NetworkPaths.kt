package org.evensteven.phone.ui.settings

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.PathKind
import org.evensteven.phone.model.PathProfile
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.TurnRelayTransport
import org.evensteven.phone.model.turnRelayTransportLabelRes
import org.evensteven.phone.network.EmbeddedTailscaleState

/** Name on screen: translated for Direct, the user's own for a saved path. */
@Composable
internal fun PathProfile.shownName(): String =
    if (kind == PathKind.DIRECT) stringResource(R.string.network_path_direct) else name

internal enum class PathState(@param:StringRes val label: Int) {
    UP(R.string.network_path_state_up),
    NEEDS_SIGN_IN(R.string.network_path_state_sign_in),
    DOWN(R.string.network_path_state_down),
    UNUSED(R.string.network_path_state_unused),
}

/** Tailscale knows its own state. Any other path is up when a line really is registered over it. */
internal fun pathState(
    profile: PathProfile,
    lines: List<SipAccount>,
    statuses: Map<String, AccountStatus>,
    tailscale: EmbeddedTailscaleState,
): PathState {
    if (profile.kind == PathKind.TAILNET) {
        return when (tailscale) {
            EmbeddedTailscaleState.RUNNING -> PathState.UP
            EmbeddedTailscaleState.NEEDS_LOGIN -> PathState.NEEDS_SIGN_IN
            else -> if (lines.any { it.enabled }) PathState.DOWN else PathState.UNUSED
        }
    }
    val active = lines.filter { it.enabled }
    return when {
        active.isEmpty() -> PathState.UNUSED
        active.any { statuses[it.id]?.state == RegistrationState.REGISTERED } -> PathState.UP
        else -> PathState.DOWN
    }
}

@Composable
internal fun PathWarning(text: String, tag: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.testTag(tag),
    )
}

/** Settings > Network paths (#52, #53). */
@Composable
internal fun NetworkPathsSection(
    app: EvenStevenApp,
    accounts: List<SipAccount>,
    statuses: Map<String, AccountStatus>,
    tailscale: EmbeddedTailscaleState,
) {
    val paths by app.sipAccountRepository.paths.collectAsState()
    var editing by remember { mutableStateOf<PathProfile?>(null) }
    var deleting by remember { mutableStateOf<PathProfile?>(null) }
    val context = LocalContext.current
    fun refused() = Toast.makeText(context, R.string.sip_account_store_unreadable, Toast.LENGTH_LONG).show()

    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("network_paths")) {
        SettingsSectionHeader(stringResource(R.string.network_paths_title))
        Text(
            stringResource(R.string.network_paths_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        paths.all.forEach { profile ->
            val lines = accounts.filter { it.pathProfileId == profile.id }
            PathCard(
                profile = profile,
                state = pathState(profile, lines, statuses, tailscale),
                lines = lines,
                onEdit = { editing = profile },
                onDelete = { deleting = profile },
            )
        }
        TextButton(onClick = { editing = newRelayPath() }, modifier = Modifier.testTag("network_path_add")) {
            Icon(Icons.Rounded.Add, contentDescription = null)
            Text(stringResource(R.string.network_path_add))
        }
        Spacer(Modifier.height(8.dp))
    }

    editing?.let { profile ->
        PathProfileEditorDialog(
            initial = profile,
            isNameFree = { paths.isNameFree(it, exceptId = profile.id) },
            onSave = {
                if (app.sipAccountRepository.savePathProfile(it)) {
                    app.callCoordinator.syncSipAccounts(app.sipAccountRepository.getAccounts())
                    editing = null
                } else {
                    refused()
                }
            },
            onDismiss = { editing = null },
        )
    }
    deleting?.let { profile ->
        val users = accounts.filter { it.pathProfileId == profile.id }
        AlertDialog(
            onDismissRequest = { deleting = null },
            text = {
                Text(
                    if (users.isEmpty()) stringResource(R.string.network_path_delete_question, profile.name)
                    else stringResource(R.string.network_path_in_use, users.joinToString { it.effectiveLabel })
                )
            },
            confirmButton = {
                if (users.isEmpty()) {
                    TextButton(
                        onClick = {
                            if (!app.sipAccountRepository.deletePathProfile(profile.id)) refused()
                            deleting = null
                        },
                        modifier = Modifier.testTag("network_path_delete_confirm"),
                    ) { Text(stringResource(R.string.delete)) }
                }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) {
                    Text(stringResource(if (users.isEmpty()) R.string.cancel else R.string.close))
                }
            },
        )
    }
}

internal fun newRelayPath() = PathProfile(name = "")

@Composable
private fun PathCard(
    profile: PathProfile,
    state: PathState,
    lines: List<SipAccount>,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().testTag("network_path_${profile.id}"),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(profile.shownName(), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(state.label),
                style = MaterialTheme.typography.bodySmall,
                color = when (state) {
                    PathState.DOWN, PathState.NEEDS_SIGN_IN -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (lines.isNotEmpty()) {
                Text(
                    stringResource(R.string.network_path_lines, lines.joinToString { it.effectiveLabel }),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (profile.directAudio) {
                PathWarning(stringResource(R.string.network_path_direct_audio), "network_path_direct_audio")
            }
            if (!profile.isBuiltIn) {
                Row {
                    TextButton(onClick = onEdit) { Text(stringResource(R.string.edit)) }
                    TextButton(onClick = onDelete) { Text(stringResource(R.string.delete)) }
                }
            }
        }
    }
}

/** The path picker of the line editor. An empty [selectedId] shows [fallbackName]. */
@Composable
internal fun NetworkPathPicker(
    all: List<PathProfile>,
    selectedId: String,
    fallbackName: String,
    onSelect: (String) -> Unit,
    onAdd: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.network_path_label)
    val shown = all.firstOrNull { it.id == selectedId }?.shownName() ?: fallbackName
    Box(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = shown,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { Icon(Icons.Rounded.ArrowDropDown, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(
            Modifier
                .matchParentSize()
                .clickable { open = true }
                .testTag("sip_account_editor_network_path")
                .semantics { contentDescription = "$label: $shown" }
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            all.forEach { profile ->
                DropdownMenuItem(
                    text = { Text(profile.shownName()) },
                    onClick = {
                        onSelect(profile.id)
                        open = false
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.network_path_add)) },
                leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                onClick = {
                    onAdd()
                    open = false
                },
            )
        }
    }
}

@Composable
internal fun PathProfileEditorDialog(
    initial: PathProfile,
    isNameFree: (String) -> Boolean,
    onSave: (PathProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initial.id) { mutableStateOf(initial) }
    // An old path without a TURN server may stay as it is; naming one ends the exception.
    val result = draft.copy(
        name = draft.name.trim(),
        proxyHost = draft.proxyHost.trim(),
        proxyUsername = draft.proxyUsername.trim(),
        turnHost = draft.turnHost.trim(),
        turnUsername = draft.turnUsername.trim(),
        turnRealm = draft.turnRealm.trim(),
        directAudio = initial.directAudio && draft.turnHost.isBlank(),
    )
    val nameTaken = draft.name.isNotBlank() && !isNameFree(draft.name)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (initial.name.isEmpty()) R.string.network_path_add else R.string.network_path_edit))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PathField(draft.name, R.string.network_path_name, "network_path_name") { draft = draft.copy(name = it) }
                if (nameTaken) PathWarning(stringResource(R.string.network_path_name_taken), "network_path_name_taken")
                PathField(draft.proxyHost, R.string.sip_signaling_proxy_host_hint, "network_path_proxy_host") {
                    draft = draft.copy(proxyHost = it)
                }
                PathPort(draft.proxyPort, "network_path_proxy_port") { draft = draft.copy(proxyPort = it) }
                SettingsSwitchRow(
                    title = stringResource(R.string.sip_signaling_proxy_auth_title),
                    subtitle = stringResource(R.string.sip_signaling_proxy_auth_subtitle),
                    checked = draft.proxyAuthRequired,
                    onCheckedChange = { draft = draft.copy(proxyAuthRequired = it) },
                )
                PathField(draft.proxyUsername, R.string.sip_signaling_proxy_username_hint, "network_path_proxy_user") {
                    draft = draft.copy(proxyUsername = it)
                }
                PathPassword(draft.proxyPassword, R.string.password_hint, "network_path_proxy_password") {
                    draft = draft.copy(proxyPassword = it)
                }
                SettingsSwitchRow(
                    title = stringResource(R.string.sip_signaling_proxy_tls_title),
                    subtitle = stringResource(R.string.sip_signaling_proxy_tls_subtitle),
                    checked = draft.proxyTls,
                    onCheckedChange = { draft = draft.copy(proxyTls = it) },
                )
                Text(stringResource(R.string.turn_relay_section_title), style = MaterialTheme.typography.labelMedium)
                if (result.directAudio) {
                    PathWarning(stringResource(R.string.network_path_direct_audio), "network_path_direct_audio")
                }
                PathField(draft.turnHost, R.string.turn_relay_host_hint, "network_path_turn_host") {
                    draft = draft.copy(turnHost = it)
                }
                PathPort(draft.turnPort, "network_path_turn_port") { draft = draft.copy(turnPort = it) }
                PathField(draft.turnUsername, R.string.turn_relay_username_hint, "network_path_turn_user") {
                    draft = draft.copy(turnUsername = it)
                }
                PathPassword(draft.turnPassword, R.string.turn_relay_password_hint, "network_path_turn_password") {
                    draft = draft.copy(turnPassword = it)
                }
                PathField(draft.turnRealm, R.string.turn_relay_realm_hint, "network_path_turn_realm") {
                    draft = draft.copy(turnRealm = it)
                }
                Text(stringResource(R.string.turn_relay_transport_label), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TurnRelayTransport.entries.forEach { t ->
                        FilterChip(
                            selected = draft.turnTransport == t,
                            onClick = { draft = draft.copy(turnTransport = t) },
                            label = { Text(stringResource(turnRelayTransportLabelRes(t.labelKey))) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = result.isComplete && result.name.isNotEmpty() && !nameTaken,
                onClick = { onSave(result) },
                modifier = Modifier.testTag("network_path_save"),
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun PathField(value: String, @StringRes label: Int, tag: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}

@Composable
private fun PathPort(value: Int?, tag: String, onChange: (Int?) -> Unit) {
    OutlinedTextField(
        value = value?.toString().orEmpty(),
        // Five digits at most, so the number always fits and none is dropped silently.
        onValueChange = { onChange(filterPortInput(it).take(5).toIntOrNull()) },
        label = { Text(stringResource(R.string.port_hint)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}

@Composable
private fun PathPassword(value: String, @StringRes label: Int, tag: String, onChange: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = stringResource(if (visible) R.string.hide_password else R.string.show_password),
                )
            }
        },
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}

/** Under each line: which path it uses, and the warning when its audio bypasses that path. */
@Composable
internal fun LinePathRow(app: EvenStevenApp, line: SipAccount) {
    val paths by app.sipAccountRepository.paths.collectAsState()
    val path = paths.byId(line.pathProfileId) ?: return
    if (path.kind == PathKind.DIRECT) return
    Column(Modifier.padding(horizontal = 14.dp).testTag("line_network_path_${line.id}")) {
        Text(
            stringResource(R.string.network_path_via, path.shownName()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (path.directAudio) {
            PathWarning(stringResource(R.string.network_path_direct_audio), "line_direct_audio_${line.id}")
        }
    }
}
