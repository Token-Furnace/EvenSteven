package org.evensteven.phone.ui.settings

import android.media.RingtoneManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SimCard
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.data.SimStatus
import org.evensteven.phone.model.withoutInventedSip
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.FailedCallFacts
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipSignInInput
import org.evensteven.phone.model.SipSignInKind
import org.evensteven.phone.model.SipSignInMessageFactory
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.isBuiltInTailscaleOffline
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingTone
import org.evensteven.phone.service.SipEngineSettingsState
import org.evensteven.phone.service.internetTypeNow
import org.evensteven.phone.sip.CertDateClockSkew
import org.evensteven.phone.sip.sipUri
import org.evensteven.phone.ui.callFailureDetails
import org.evensteven.phone.ui.components.CallFailureDialog
import org.evensteven.phone.ui.components.SipSignInConnectivity
import org.evensteven.phone.ui.components.SipSignInLines
import org.evensteven.phone.ui.components.failureVerdictForSignIn
import org.evensteven.phone.ui.components.sipSignInMeaningLine
import org.evensteven.phone.ui.components.sipSignInUiText
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.model.registrationStateLabelRes
import org.evensteven.phone.network.TailscaleMonitor
import java.io.File

// ---------- SIM lines section (narrow inputs; parent owns LazyColumn keys/contentTypes) ----------

/**
 * #844: one-line ring summary for a line card ("Default", "Silent",
 * "Custom + vibrate", an actual preinstalled tone title, ...). Single place so
 * SIM and SIP cards stay consistent. A custom tone whose file is gone reads as
 * missing - the ring resolver falls back to the system default at call time, so
 * the summary must not claim a working custom tone.
 */
@Composable
internal fun ringSummaryText(settings: AccountRingSettings?): String {
    val s = settings ?: AccountRingSettings.DEFAULT
    val customFileExists = remember(s.tone) {
        (s.tone as? RingTone.Custom)?.let { File(it.path).exists() } ?: true
    }
    val state = ringSummaryState(s, customFileExists)
    val base = when (state.kind) {
        RingSummaryKind.SILENT -> stringResource(R.string.ring_summary_silent)
        RingSummaryKind.VIBRATE_ONLY -> stringResource(R.string.ring_summary_vibrate_only)
        RingSummaryKind.CUSTOM -> stringResource(R.string.ring_summary_custom)
        RingSummaryKind.CUSTOM_MISSING -> stringResource(R.string.ring_summary_custom_missing)
        RingSummaryKind.TONE ->
            preinstalledToneTitle((s.tone as RingTone.Preinstalled).uri)
                ?: stringResource(R.string.ring_summary_tone)
        RingSummaryKind.DEFAULT -> stringResource(R.string.ring_summary_default)
    }
    return if (state.extraVibrate) {
        stringResource(R.string.ring_summary_vibrate_suffix, base)
    } else {
        base
    }
}

/** #844: the device's own title for a preinstalled ringtone, so the card names the actual choice. */
@Composable
private fun preinstalledToneTitle(uri: String): String? {
    val context = LocalContext.current
    return remember(uri) {
        runCatching {
            RingtoneManager.getRingtone(context, Uri.parse(uri))?.getTitle(context)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}

@Composable
internal fun SimSectionHeader(status: SimStatus, hasLines: Boolean, onAllowAccess: () -> Unit) {
    SettingsSectionHeader(title = stringResource(R.string.section_sim_cards))
    Spacer(Modifier.height(8.dp))
    if (!hasLines) {
        val message = when (simEmptyReason(status)) {
            SimEmptyReason.PERMISSION_REQUIRED -> R.string.sim_permission_required
            SimEmptyReason.DISCOVERY_UNAVAILABLE -> R.string.sim_discovery_unavailable
            SimEmptyReason.NONE_DETECTED -> R.string.sim_none_detected
        }
        Text(
            text = stringResource(message),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 6.dp)
        )
        if (message == R.string.sim_permission_required) {
            TextButton(onClick = onAllowAccess, modifier = Modifier.testTag("settings_sim_allow")) {
                Text(stringResource(R.string.allow))
            }
        }
    }
}

@Composable
internal fun SimLineCard(
    sim: SimLineDescriptor,
    ringSummary: String,
    onRenameClick: (SimLineDescriptor) -> Unit,
    onRingClick: (SimLineDescriptor) -> Unit
) {
    // #844: the visible text is the summary; TalkBack also gets the line name.
    val ringDescription = stringResource(R.string.ring_button_a11y, sim.effectiveLabel, ringSummary)
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Rounded.SimCard,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = sim.effectiveLabel,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val sub = simSubtitle(
                    effectiveLabel = sim.effectiveLabel,
                    systemLabel = sim.systemLabel,
                    phoneNumber = sim.phoneNumber,
                    slotIndex = sim.slotIndex,
                    separator = stringResource(R.string.display_separator_bullet)
                )
                Text(
                    text = sub,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(
                onClick = { onRingClick(sim) },
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier
                    .testTag("sim_ring_button")
                    .semantics { contentDescription = ringDescription }
            ) {
                Text(
                    text = stringResource(R.string.ring_button, ringSummary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(onClick = { onRenameClick(sim) }) {
                Text(stringResource(R.string.rename))
            }
        }
    }
}

// ---------- SIP accounts section ----------

@Composable
internal fun SipSectionHeader(
    isEmpty: Boolean,
    onReconnectAll: () -> Unit,
    onAddClick: () -> Unit
) {
    Spacer(Modifier.height(14.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SettingsSectionHeader(
            title = stringResource(R.string.section_sip_accounts),
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onReconnectAll) {
            Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.reconnect_all_button), modifier = Modifier.size(20.dp))
        }
        FilledTonalButton(onClick = onAddClick) {
            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.add))
        }
    }
    Spacer(Modifier.height(6.dp))
    if (isEmpty) {
        Text(
            text = stringResource(R.string.accounts_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp)
        )
    }
}

@Composable
internal fun SipAccountCard(
    acc: SipAccount,
    status: AccountStatus?,
    // #844: defaulted so existing previews/tests keep compiling unchanged.
    ringSummary: String = "",
    onToggle: (SipAccount, Boolean) -> Unit,
    onEditClick: (SipAccount) -> Unit,
    onDeleteClick: (String) -> Unit,
    onRingClick: (SipAccount) -> Unit = {},
    // Issue #752: one-tap remedy for the built-in-offline refusal. The
    // parent wires this to the same enable path as the Network card
    // switch; shown only when built-in Tailscale is actually off.
    onTurnOnBuiltInTailscale: () -> Unit = {},
    builtInTailscaleEnabled: Boolean = true
) {
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // #864: the card's own More info dialog for the sign-in message.
    var showSignInDetails by remember { mutableStateOf(false) }
    val state = status?.state ?: RegistrationState.UNREGISTERED
    val statusColor = when (sipDotTone(status?.state, acc.enabled)) {
        SipDotTone.REGISTERED -> Color(0xFF34A853)
        SipDotTone.REGISTERING -> Color(0xFFFBBC04)
        SipDotTone.ERROR -> MaterialTheme.colorScheme.error
        SipDotTone.UNREGISTERED -> MaterialTheme.colorScheme.outline
        // Disabled (issue #546) is muted, never the error/offline reading.
        SipDotTone.DISABLED -> MaterialTheme.colorScheme.outlineVariant
    }
    // Issue #752: an enabled relay-required line refused only because
    // built-in Tailscale is off gets a one-tap remedy instead of the
    // dead-end raw detail. Disabled lines never show it (#546 above).
    val showTurnOnBuiltInTailscale =
        acc.enabled && !builtInTailscaleEnabled && status?.isBuiltInTailscaleOffline() == true
    // #844: the visible text is the summary; TalkBack also gets the line name.
    val ringDescription = stringResource(R.string.ring_button_a11y, acc.effectiveLabel, ringSummary)

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    // #1192: one toggleable stop per switch row; the label texts merge
                    // into the row stop, so the Switch below is visual only.
                    .toggleable(
                        value = acc.enabled,
                        enabled = !acc.requiresPolicyReview,
                        role = Role.Switch,
                        onValueChange = { onToggle(acc, it) }
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusColor)
                )
                Spacer(Modifier.width(10.dp))
                val accountTitle = if (acc.requiresPolicyReview) stringResource(R.string.edit_account_title)
                else "${acc.username}@${acc.domain}:${acc.port} (${acc.transport.label})"
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = acc.effectiveLabel,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        sipTailnetBadge(acc.useEmbeddedTailscale, TailscaleMonitor.isTailscaleAddress(acc.domain), acc.enabled)?.let { badge ->
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.tertiaryContainer
                            ) {
                                Text(
                                    text = badge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                        }
                        sipEncryptionBadge(acc.mediaEncryption, acc.enabled)?.let { badge ->
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Text(
                                    text = badge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = accountTitle,
                        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(
                    checked = acc.enabled,
                    enabled = !acc.requiresPolicyReview,
                    onCheckedChange = null
                )
            }

            Spacer(Modifier.height(6.dp))
            // A disabled account (issue #546) never shows Online/Offline registration
            // wording: it is not a registration failure, and any stale detail is dropped.
            val detailText = if (!acc.enabled) {
                stringResource(R.string.reg_disabled)
            } else buildString {
                append(stringResource(registrationStateLabelRes(state.labelKey)))
                if (withoutInventedSip(status?.detail.orEmpty()).isNotBlank()) {
                    append(" • ")
                    // #625: a date-shaped failure detail renders the localized
                    // clock-skew hint instead of the bare TLS error (helper
                    // KDoc carries the rationale).
                    val detail = status!!.detail
                    val clockLabel = CertDateClockSkew.clockSkewLabel(
                        detail,
                        stringResource(R.string.cert_date_wrong)
                    )
                    if (clockLabel != null) {
                        append(clockLabel)
                    } else if (showTurnOnBuiltInTailscale) {
                        // Issue #752: replace the dead-end raw detail
                        // with the localized one-tap remedy (the
                        // whole line is the button below).
                        append(stringResource(R.string.turn_on_builtin_tailscale))
                    } else {
                        append(withoutInventedSip(detail))
                    }
                }
            }
            // #864 part 1: the sign-in message owns the status area when the
            // registration refusal has one; every earlier remedy (clock skew,
            // built-in Tailscale offline, the Tailscale remedy suffix) keeps
            // the legacy rendering, and the factory returning null (remedy
            // suffix) preserves the legacy remedy UI unchanged.
            val context = LocalContext.current
            val signInMessage = if (!acc.enabled) null else
                SipSignInMessageFactory.messageFor(
                    SipSignInInput(
                        state = status?.state ?: RegistrationState.UNREGISTERED,
                        detail = status?.detail.orEmpty(),
                        structuredCode = status?.sipCode,
                        structuredPhrase = status?.sipPhrase,
                        authSent = status?.signInAuthSent ?: false,
                        hasInternet = SipSignInConnectivity.hasInternet(context),
                        internetDetail = SipSignInConnectivity.internetDetail(context),
                    )
                )
            // #983: at large font the status gets its own full width and wraps.
            val largeFont = LocalDensity.current.fontScale >= 1.3f
            val statusLines = if (largeFont) Int.MAX_VALUE else 1
            val statusLine: @Composable (Modifier) -> Unit = { statusModifier ->
                if (showTurnOnBuiltInTailscale) {
                    // Issue #752: the status line itself is the one-tap
                    // action (same enable path as the Network switch).
                    TextButton(
                        onClick = onTurnOnBuiltInTailscale,
                        modifier = statusModifier
                            .testTag("settings_sip_turn_on_builtin_tailscale"),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = detailText,
                            style = MaterialTheme.typography.labelSmall,
                            color = statusColor,
                            maxLines = statusLines,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else if (signInMessage != null &&
                    !CertDateClockSkew.isClockSkewText(status?.detail)
                ) {
                    // #864 part 1: the sign-in message replaces the raw
                    // "Error • detail" line; it wraps at large font like the
                    // status line it replaces.
                    // #864: the More info button only when there is more to
                    // show: a meaning line, one of the app's own facts (line,
                    // server, connection, failure time), or the invalid-address
                    // line+address pair which always shows both.
                    val hasMoreToShow =
                        sipSignInMeaningLine(context, signInMessage) != null ||
                            acc.effectiveLabel.isNotBlank() ||
                            acc.domain.isNotBlank() ||
                            listOfNotNull(internetTypeNow(context), acc.transport.label)
                                .joinToString(" · ").isNotBlank() ||
                            (status?.failedAtMs ?: 0) > 0L ||
                            signInMessage.kind == SipSignInKind.LOCAL_INVALID_ADDRESS
                    SipSignInLines(
                        message = signInMessage,
                        modifier = statusModifier,
                        color = statusColor,
                        // #864: whenever there is more to show, the More info
                        // button under the code opens it in the same message.
                        onMoreInfo = { showSignInDetails = true }.takeIf { hasMoreToShow },
                    )
                } else {
                    Text(
                        text = detailText,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        modifier = statusModifier,
                        maxLines = statusLines,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (largeFont) statusLine(Modifier.fillMaxWidth())
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (largeFont) Spacer(Modifier.weight(1f)) else statusLine(Modifier.weight(1f))
                TextButton(
                    onClick = { onRingClick(acc) },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier
                        .testTag("sip_ring_button")
                        .semantics { contentDescription = ringDescription }
                ) {
                    Text(
                        text = stringResource(R.string.ring_button, ringSummary),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = { onEditClick(acc) },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        Icons.Rounded.Edit,
                        contentDescription = stringResource(R.string.edit),
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(
                    onClick = { showDeleteConfirm = true },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        Icons.Rounded.Delete,
                        contentDescription = stringResource(R.string.delete),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            // #864: More info on the SIP account card opens the sign-in
            // message's own dialog in the same message: the meaning line first,
            // then the app's own facts.
            if (showSignInDetails) {
                val msg = signInMessage
                if (msg == null) {
                    showSignInDetails = false
                } else {
                    val meaningLine = sipSignInMeaningLine(context, msg)
                    // #864: mirror the dial dialog's facts threading: the line
                    // label first via lineDetail (its facts entry dropped to avoid
                    // a duplicate line fact), the account's SIP address with it
                    // for the invalid-address kind, then server/time/connection.
                    val lineShown = acc.effectiveLabel.takeIf { it.isNotBlank() }
                    val verdict = failureVerdictForSignIn(
                        sipSignInUiText(msg),
                        msg,
                        meaningLine = meaningLine,
                        lineDetail = lineShown?.let {
                            context.getString(
                                R.string.label_value_format,
                                context.getString(R.string.recents_call_card_line),
                                it,
                            )
                        },
                        addressDetail = acc.sipUri,
                        restDetails = callFailureDetails(
                            context,
                            FailedCallFacts(
                                line = lineShown,
                                server = "${acc.domain}:${acc.port}".takeIf { acc.domain.isNotBlank() },
                                connection = listOfNotNull(internetTypeNow(context), acc.transport.label)
                                    .joinToString(" · ").ifBlank{null},
                            ),
                            status?.failedAtMs ?: 0,
                        ).drop(if (lineShown == null) 0 else 1),
                    )
                    CallFailureDialog(
                        verdict = verdict,
                        onDismiss = { showSignInDetails = false },
                    )
                }
            }
        }
    }

    // Issue #49: deleting a line is destructive and irreversible, so the
    // trash tap only opens this confirmation. Cancel (also back/outside
    // dismiss) is the safe default and never deletes; only the explicit
    // Delete button calls through.
    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.delete_line_title)) },
            text = {
                Text(stringResource(R.string.delete_line_message, acc.effectiveLabel))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteClick(acc.id)
                    }
                ) {
                    Text(
                        stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

// ---------- SIP engine choice section (issue #47) ----------

/**
 * Global SIP engine choice. Lists every known kind, disables the ones this
 * build cannot construct, shows the persisted request, else the running
 * engine, else the bundled default kind, and surfaces deferral plus the
 * localized unavailable/construction error. Stateless: the sheet owns
 * coordinator state.
 */
@Composable
internal fun SipEngineSection(
    state: SipEngineSettingsState,
    onSelect: (SipEngineKind) -> Unit
) {
    val context = LocalContext.current
    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(Modifier.height(14.dp))
    SettingsSectionHeader(title = stringResource(R.string.section_sip_engine))
    Spacer(Modifier.height(4.dp))
    // Fresh install: neither a persisted choice nor a running engine exists
    // yet, but first use constructs the bundled default kind (the registry's
    // absent default). Mirror its availability gate so a row reads as selected
    // exactly when that default would actually be constructed.
    val defaultKind = sipEngineDefaultKind(state.available.toSet())
    // #1300 final decision: in a build without the Baresip native library
    // the Baresip row stays visible but greyed out (not selectable), with
    // the contributor subtitle; tapping the disabled row opens the
    // contributor popup (Help bring Baresip to EvenSteven, #1346 issue link)
    // so the choice is explained without ever changing the engine.
    var showBaresipUnavailableDialog by remember { mutableStateOf(false) }
    SipEngineKind.entries.forEach { kind ->
        val available = kind in state.available
        val greyedPopup = kind == SipEngineKind.BARESIP && !available
        val selected = (state.requested ?: state.active ?: defaultKind) == kind
        Row(
            modifier = Modifier
                .fillMaxWidth().heightIn(min = 48.dp)
                .selectable(
                    selected = selected,
                    enabled = available || greyedPopup,
                    role = Role.RadioButton,
                    onClick = {
                        if (greyedPopup) {
                            showBaresipUnavailableDialog = true
                        } else {
                            onSelect(kind)
                        }
                    }
                )
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = available,
                modifier = Modifier.padding(12.dp).testTag(if (kind == SipEngineKind.LINPHONE) "sip_engine_radio_linphone" else "sip_engine_radio_baresip")
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = sipEngineLabel(kind),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium
                )
                if (!available && kind != SipEngineKind.BARESIP) {
                    Text(
                        text = stringResource(R.string.sip_engine_unavailable_option),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (!available && kind == SipEngineKind.BARESIP) {
                    Text(
                        text = stringResource(R.string.sip_engine_baresip_unavailable_option),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
    if (showBaresipUnavailableDialog) {
        AlertDialog(
            onDismissRequest = { showBaresipUnavailableDialog = false },
            title = { Text(stringResource(R.string.sip_engine_baresip_unavailable_title)) },
            confirmButton = {
                TextButton(onClick = { showBaresipUnavailableDialog = false }) {
                    Text(stringResource(R.string.sip_engine_baresip_unavailable_close))
                }
            },
            dismissButton = {
                TextButton(onClick = { context.openBaresipIssue() }) {
                    Text(stringResource(R.string.sip_engine_baresip_unavailable_github))
                }
            },
            text = { Text(stringResource(R.string.sip_engine_baresip_unavailable_message)) }
        )
    }
    val active = state.active
    if (state.switchPending && active != null) {
        Text(
            text = stringResource(R.string.sip_engine_active_hint, sipEngineLabel(active)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    state.error?.let { message ->
        Spacer(Modifier.height(4.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
}

/** #1300: opens the newcomer-friendly Baresip contributor issue (#1346). */
fun Context.openBaresipIssue() {
    runCatching {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://github.com/Token-Furnace/EvenSteven/issues/1346")
        ).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        startActivity(intent)
    }
}
