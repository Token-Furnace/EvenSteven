package org.evensteven.phone.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.ArrowDropUp
import androidx.compose.material.icons.rounded.ArrowUpward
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.PathKind
import org.evensteven.phone.model.PathProfile
import org.evensteven.phone.model.PathProfiles
import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.sanitizeCallerIdName
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.model.nameKey
import org.evensteven.phone.model.providerPresetNameRes
import org.evensteven.phone.model.sipMediaEncryptionLabelRes
import org.evensteven.phone.sip.VideoCapabilityPolicy

// ---------- SIP account editor ----------

@Composable
internal fun SipAccountEditorDialog(
    existing: SipAccount?,
    onSave: (SipAccount) -> Unit,
    onDismiss: () -> Unit,
    paths: PathProfiles = PathProfiles(),
    accounts: List<SipAccount> = emptyList(),
    /** False when the new path could not be stored. */
    onSavePath: (PathProfile) -> Boolean = { false },
    // Issue #365: trailing default keeps unattached call sites compiling; the
    // settings screen should pass its built-in-Tailscale enabled flag so a new
    // account on a tailnet-only PBX is created with the relay switch ON.
    embeddedTailscaleEnabled: Boolean = false
) {
    var preset by remember(existing) { mutableStateOf(existing?.preset ?: ProviderPreset.LOCAL_PBX) }
    var displayName by remember(existing) { mutableStateOf(existing?.displayName ?: "") }
    // Issue #557: hard cap 15 — an older saved longer value is shown (and
    // will be saved/sent) cut to the cap, never the raw stored length.
    var callerIdName by remember(existing) {
        mutableStateOf(existing?.callerIdName?.let { sanitizeCallerIdName(it) } ?: "")
    }
    var username by remember(existing) { mutableStateOf(existing?.username ?: "") }
    var password by remember(existing) { mutableStateOf(existing?.password ?: "") }
    var domain by remember(existing) { mutableStateOf(existing?.domain ?: preset.defaultDomain) }
    var port by remember(existing) { mutableStateOf((existing?.port ?: preset.defaultPort).toString()) }
    val review = existing?.requiresPolicyReview == true
    var transport by remember(existing) {
        mutableStateOf<SipTransport?>(if (review) null else existing?.transport ?: preset.defaultTransport)
    }
    var authUsername by remember(existing) { mutableStateOf(existing?.authUsername ?: "") }
    var outboundProxy by remember(existing) { mutableStateOf(existing?.outboundProxy ?: "") }
    // #52/#53: one path for sign-in and calls. Empty only for a line still under policy review:
    // its own settings then choose the path, as they do for every line of an older version.
    var pathId by remember(existing) {
        mutableStateOf(defaultPathId(existing, embeddedTailscaleEnabled))
    }
    val ownPath = remember(existing, paths) {
        existing?.let { paths.bind(it.copy(pathProfileId = "")) }?.let { (next, line) -> next.byId(line.pathProfileId) }
    }
    var newPath by remember { mutableStateOf<PathProfile?>(null) }
    var mediaEncryption by remember(existing) {
        mutableStateOf<SipMediaEncryption?>(if (review) null else existing?.mediaEncryption ?: SipMediaEncryption.NONE)
    }
    var mediaEncryptionMandatory by remember(existing) { mutableStateOf(existing?.mediaEncryptionMandatory ?: false) }
    // Issue #750 Part B: per-account video permission form state, seeded by
    // the presentation rule for the account's starting domain (new accounts
    // follow the capability default, existing accounts their stored value).
    var videoEnabledState by remember(existing) {
        mutableStateOf(
            sipVideoControlPresentation(
                capability = VideoCapabilityPolicy.videoCapability(existing?.domain ?: preset.defaultDomain),
                isNewAccount = existing == null,
                storedVideoEnabled = existing?.videoEnabled ?: true,
            ).checkboxChecked
        )
    }
    var showVideoInfo by remember { mutableStateOf(false) }
    var showPassword by remember(existing) { mutableStateOf(false) }
    var providerMenuExpanded by remember { mutableStateOf(false) }
    var encryptionMenuExpanded by remember { mutableStateOf(false) }

    val selectedProviderLabel = if (preset.nameKey != null) {
        stringResource(providerPresetNameRes(preset.nameKey)!!)
    } else if (preset.regionTag.isNotEmpty()) {
        "${preset.brandName} (${preset.regionTag})"
    } else {
        preset.brandName
    }

    val path = paths.byId(pathId) ?: ownPath
    // One address on two paths would make both lines take turns at the server (#52).
    val conflict = PathProfiles.conflict(
        (existing ?: SipAccount(displayName = "", username = "", password = "", domain = ""))
            .copy(username = username, domain = domain, pathProfileId = path?.id.orEmpty()),
        accounts,
    )
    val conflictedBefore = existing != null && PathProfiles.conflict(existing, accounts) != null

    newPath?.let { draft ->
        PathProfileEditorDialog(
            initial = draft,
            isNameFree = { paths.isNameFree(it) },
            onSave = {
                if (onSavePath(it)) {
                    pathId = it.id
                    newPath = null
                }
            },
            onDismiss = { newPath = null },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (existing == null) R.string.new_account_title else R.string.edit_account_title
                )
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (existing == null) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = selectedProviderLabel,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.provider_label)) },
                            trailingIcon = {
                                Icon(
                                    imageVector = if (providerMenuExpanded) Icons.Rounded.ArrowDropUp else Icons.Rounded.ArrowDropDown,
                                    contentDescription = null
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .clickable { providerMenuExpanded = true }
                        )
                        DropdownMenu(
                            expanded = providerMenuExpanded,
                            onDismissRequest = { providerMenuExpanded = false }
                        ) {
                            ProviderPreset.entries.forEach { p ->
                                val pNameRes = p.nameKey
                                val itemLabel = if (pNameRes != null) {
                                    stringResource(providerPresetNameRes(pNameRes)!!)
                                } else if (p.regionTag.isNotEmpty()) {
                                    "${p.brandName} (${p.regionTag})"
                                } else {
                                    p.brandName
                                }
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = itemLabel,
                                            fontWeight = if (preset == p) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (preset == p) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                        )
                                    },
                                    onClick = {
                                        val applied = applySipPreset(p, domain, displayName)
                                        preset = applied.preset
                                        domain = applied.domain
                                        port = applied.portText
                                        if (!review) transport = applied.transport
                                        pathId = pathIdForPreset(pathId, applied.useEmbeddedTailscale || embeddedTailscaleEnabled)
                                        displayName = applied.displayName
                                        // #750 Part B: re-seed the video switch from the
                                        // presentation rule for the preset's domain
                                        // (new accounts: capability default; existing:
                                        // their stored choice).
                                        videoEnabledState = sipVideoControlPresentation(
                                            capability = VideoCapabilityPolicy.videoCapability(applied.domain),
                                            isNewAccount = existing == null,
                                            storedVideoEnabled = existing?.videoEnabled ?: true,
                                        ).checkboxChecked
                                        providerMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text(stringResource(R.string.account_name_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                // Issue #516: Caller ID name is a SEPARATE attribute from
                // the line label above (shown exactly as 'Caller ID Name:').
                OutlinedTextField(
                    value = callerIdName,
                    // Raw value (no truncate): >15 shows error + counter and Save
                    // stays disabled via isValidCallerIdName gate (issue #516).
                    onValueChange = { callerIdName = it },
                    label = { Text(stringResource(R.string.account_caller_id_name)) },
                    singleLine = true,
                    isError = !isValidCallerIdName(callerIdName),
                    supportingText = {
                        Column {
                            Text(
                                stringResource(
                                    if (!isValidCallerIdName(callerIdName)) {
                                        R.string.account_caller_id_name_error
                                    } else {
                                        R.string.account_caller_id_name_hint
                                    }
                                )
                            )
                            Text(
                                stringResource(
                                    R.string.account_caller_id_name_counter,
                                    callerIdName.length,
                                    org.evensteven.phone.model.CALLER_ID_NAME_MAX_LENGTH
                                )
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("account_caller_id_name")
                )
                Text(
                    stringResource(R.string.account_caller_id_provider_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(stringResource(R.string.username_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.password_hint)) },
                    singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                imageVector = if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = stringResource(if (showPassword) R.string.hide_password else R.string.show_password)
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = domain,
                        onValueChange = { domain = it },
                        label = { Text(stringResource(R.string.server_hint)) },
                        singleLine = true,
                        modifier = Modifier.weight(2f)
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = filterPortInput(it) },
                        label = { Text(stringResource(R.string.port_hint)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }

                Text(stringResource(R.string.transport_label), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SipTransport.entries.forEach { t ->
                        FilterChip(
                            selected = transport == t,
                            onClick = {
                                transport = t
                                port = portTextAfterTransportSwitch(port, t)
                            },
                            label = { Text(t.label) }
                        )
                    }
                }

                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = mediaEncryption?.let { stringResource(sipMediaEncryptionLabelRes(it.labelKey)) }.orEmpty(),
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.media_encryption_label)) },
                        trailingIcon = {
                            Icon(
                                imageVector = if (encryptionMenuExpanded) Icons.Rounded.ArrowDropUp else Icons.Rounded.ArrowDropDown,
                                contentDescription = null
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .clickable { encryptionMenuExpanded = true }
                    )
                    DropdownMenu(
                        expanded = encryptionMenuExpanded,
                        onDismissRequest = { encryptionMenuExpanded = false }
                    ) {
                        SipMediaEncryption.entries.forEach { enc ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(sipMediaEncryptionLabelRes(enc.labelKey)),
                                        fontWeight = if (mediaEncryption == enc) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (mediaEncryption == enc) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                onClick = {
                                    mediaEncryption = enc
                                    mediaEncryptionMandatory = mediaEncryptionMandatoryAfterSelection(enc, mediaEncryptionMandatory)
                                    encryptionMenuExpanded = false
                                }
                            )
                        }
                    }
                }
                if (mediaEncryption != null && mediaEncryption != SipMediaEncryption.NONE) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.media_encryption_mandatory_title),
                        subtitle = stringResource(R.string.media_encryption_mandatory_subtitle),
                        checked = mediaEncryptionMandatory,
                        onCheckedChange = { mediaEncryptionMandatory = it }
                    )
                }

                // Issue #750 Part B: per-account video permission. A provider
                // known to reject video (voip.ms today) gets no checkbox, only
                // the "Why no video?" info button; everyone else gets the
                // switch (new accounts default OFF unless known-capable).
                val videoPresentation = sipVideoControlPresentation(
                    capability = VideoCapabilityPolicy.videoCapability(domain),
                    isNewAccount = existing == null,
                    storedVideoEnabled = existing?.videoEnabled ?: true,
                )
                if (videoPresentation.showCheckbox) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.video),
                        subtitle = stringResource(R.string.sip_account_video_subtitle),
                        checked = videoEnabledState,
                        onCheckedChange = { videoEnabledState = it },
                        testTag = "settings_sip_account_video_checkbox"
                    )
                } else if (videoPresentation.showInfoButton) {
                    TextButton(
                        onClick = { showVideoInfo = true },
                        modifier = Modifier.testTag("settings_sip_account_video_info_button")
                    ) {
                        Text(stringResource(R.string.sip_account_video_info))
                    }
                    Text(
                        text = stringResource(R.string.sip_video_not_supported_line),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                OutlinedTextField(
                    value = authUsername,
                    onValueChange = { authUsername = it },
                    label = { Text(stringResource(R.string.auth_user_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = outboundProxy,
                    onValueChange = { outboundProxy = it },
                    label = { Text(stringResource(R.string.outbound_proxy_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                NetworkPathPicker(
                    all = paths.all,
                    selectedId = pathId,
                    fallbackName = ownPath?.shownName().orEmpty(),
                    onSelect = { pathId = it },
                    onAdd = { newPath = newRelayPath() },
                )
                if (path?.directAudio == true) {
                    PathWarning(stringResource(R.string.network_path_direct_audio), "network_path_direct_audio")
                }
                if (path?.kind == PathKind.SOCKS_TURN && transport != SipTransport.TLS) {
                    PathWarning(stringResource(R.string.network_path_needs_tls), "network_path_needs_tls")
                }
                conflict?.let {
                    PathWarning(stringResource(R.string.network_path_conflict, it.effectiveLabel), "network_path_conflict")
                }
            }
        },
        confirmButton = {
            val valid = isValidSipAccountForm(username, domain) &&
                isValidCallerIdName(callerIdName) &&
                (conflict == null || conflictedBefore) &&
                transport != null && mediaEncryption != null
            Button(
                enabled = valid,
                onClick = {
                    val selectedTransport = transport ?: return@Button
                    val selectedMedia = mediaEncryption ?: return@Button
                    val parsedPort = parsePort(port, selectedTransport)
                    // #750 Part B: video-unsupported providers always save OFF;
                    // everyone else saves the switch state.
                    val videoAtSave = sipVideoControlPresentation(
                        capability = VideoCapabilityPolicy.videoCapability(domain),
                        isNewAccount = existing == null,
                        storedVideoEnabled = existing?.videoEnabled ?: true,
                    )
                    val acc = (existing ?: SipAccount(
                        displayName = "",
                        username = "",
                        password = "",
                        domain = ""
                    )).copy(
                        displayName = effectiveSipDisplayName(displayName, domain),
                        callerIdName = sanitizeCallerIdName(callerIdName),
                        username = username.trim(),
                        authUsername = authUsername.trim(),
                        password = password,
                        domain = domain.trim(),
                        port = parsedPort,
                        outboundProxy = outboundProxy.trim(),
                        transport = selectedTransport,
                        preset = preset,
                        // The repository copies the settings of this path into the line.
                        pathProfileId = pathId,
                        mediaEncryption = selectedMedia,
                        requiresPolicyReview = false,
                        mediaEncryptionMandatory = effectiveMediaEncryptionMandatory(mediaEncryptionMandatory, selectedMedia),
                        videoEnabled = if (videoAtSave.showCheckbox) videoEnabledState else videoAtSave.savedVideoEnabled
                    )
                    onSave(acc)
                }
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )

    // Issue #750 Part B: "Why no video?" sheet for providers recorded as
    // video-unsupported (voip.ms today). The ONLY place the no-video notice
    // lives; no e-mail anywhere — copy switches to the provider's portal.
    if (showVideoInfo) {
        val providerName = unsupportedVideoProviderName(domain)
        val recordedAnswer = recordedVideoRejectionAnswer()
        val supportMessage = stringResource(
            R.string.sip_video_support_message,
            providerName ?: stringResource(R.string.sip_badge),
            recordedAnswer
        )
        val infoContext = LocalContext.current
        AlertDialog(
            onDismissRequest = { showVideoInfo = false },
            title = { Text(stringResource(R.string.sip_video_not_available)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(
                            R.string.sip_video_why_body,
                            providerName ?: stringResource(R.string.sip_badge)
                        )
                    )
                    Text(stringResource(R.string.sip_video_recorded_answer, recordedAnswer))
                    Text(
                        stringResource(
                            R.string.sip_video_not_evensteven,
                            providerName ?: stringResource(R.string.sip_badge)
                        )
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = supportMessage,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    Text(
                        stringResource(
                            R.string.sip_video_open_portal,
                            providerName ?: stringResource(R.string.sip_badge)
                        )
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val cm = infoContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(
                            ClipData.newPlainText(
                                infoContext.getString(R.string.sip_video_not_available),
                                supportMessage
                            )
                        )
                        Toast.makeText(infoContext, R.string.messages_copied, Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.testTag("settings_sip_account_video_info_copy")
                ) {
                    Text(stringResource(android.R.string.copy))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showVideoInfo = false },
                    modifier = Modifier.testTag("settings_sip_account_video_info_close")
                ) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
}

/**
 * Issue #365: a new line starts on Tailscale when the built-in node is enabled. An existing line
 * keeps its path, so opening the editor never moves it.
 */
internal fun defaultPathId(existing: SipAccount?, embeddedTailscaleEnabled: Boolean): String = when {
    existing != null -> existing.pathProfileId
    embeddedTailscaleEnabled -> PathProfile.TAILNET_ID
    else -> PathProfile.DIRECT_ID
}

/** A provider preset moves a line between the two built-in paths, never off a path the user saved. */
internal fun pathIdForPreset(current: String, needsTailscale: Boolean): String = when {
    current != PathProfile.DIRECT_ID && current != PathProfile.TAILNET_ID -> current
    needsTailscale -> PathProfile.TAILNET_ID
    else -> PathProfile.DIRECT_ID
}

// ---------- SIP audio codecs ----------

@Composable
internal fun AudioCodecsDialog(
    initialCodecs: List<AudioCodecInfo>,
    onSave: (List<AudioCodecInfo>) -> Unit,
    onDismiss: () -> Unit
) {
    var codecs by remember(initialCodecs) { mutableStateOf(initialCodecs) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.audio_codecs_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.audio_codecs_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                if (codecs.isEmpty()) {
                    Text(
                        text = stringResource(R.string.audio_codecs_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    codecs.forEachIndexed { index, codec ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = codec.displayTitle,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = codec.displaySubtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                                IconButton(
                                    onClick = { codecs = moveAudioCodecUp(codecs, index) },
                                    enabled = index > 0,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.ArrowUpward,
                                        contentDescription = stringResource(R.string.move_codec_up_button),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { codecs = moveAudioCodecDown(codecs, index) },
                                    enabled = index < codecs.lastIndex,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.ArrowDownward,
                                        contentDescription = stringResource(R.string.move_codec_down_button),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                Switch(
                                    checked = if (codec.isMandatoryFallback) true else codec.enabled,
                                    enabled = !codec.isMandatoryFallback,
                                    onCheckedChange = { checked ->
                                        codecs = toggleAudioCodecAt(codecs, index, checked)
                                    },
                                    modifier = Modifier.semantics { contentDescription = codec.displayTitle }
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(codecs) },
                enabled = codecs.isNotEmpty()
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
