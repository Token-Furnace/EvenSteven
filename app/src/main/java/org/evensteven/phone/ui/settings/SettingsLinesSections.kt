package org.evensteven.phone.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SimCard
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.content.Context
import org.evensteven.phone.R
import org.evensteven.phone.data.SimStatus
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.service.SipEngineSettingsState
import org.evensteven.phone.sip.CertDateClockSkew
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.model.labelRes
import org.evensteven.phone.network.TailscaleMonitor
import org.evensteven.phone.service.SipCallTransitions
import org.evensteven.phone.ui.components.ProviderIssue
import org.evensteven.phone.ui.components.ProviderIssueFill
import org.evensteven.phone.ui.components.ProviderIssueInfoButton
import org.evensteven.phone.ui.components.ProviderIssueTime
import org.evensteven.phone.ui.components.loadProviderIssues
import org.evensteven.phone.ui.components.providerIssueById

// ---------- SIM lines section (narrow inputs; parent owns LazyColumn keys/contentTypes) ----------

@Composable
internal fun SimSectionHeader(status: SimStatus, hasLines: Boolean) {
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
    }
}

@Composable
internal fun SimLineCard(sim: SimLineDescriptor, onRenameClick: (SimLineDescriptor) -> Unit) {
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
    onToggle: (SipAccount, Boolean) -> Unit,
    onEditClick: (SipAccount) -> Unit,
    onDeleteClick: (String) -> Unit,
    onProviderIssue: ((ProviderIssueWithFill) -> Unit)? = null
) {
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val state = status?.state ?: RegistrationState.UNREGISTERED
    val statusColor = when (sipDotTone(status?.state, acc.enabled)) {
        SipDotTone.REGISTERED -> Color(0xFF34A853)
        SipDotTone.REGISTERING -> Color(0xFFFBBC04)
        SipDotTone.ERROR -> MaterialTheme.colorScheme.error
        SipDotTone.UNREGISTERED -> MaterialTheme.colorScheme.outline
        // Disabled (issue #546) is muted, never the error/offline reading.
        SipDotTone.DISABLED -> MaterialTheme.colorScheme.outlineVariant
    }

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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusColor)
                )
                Spacer(Modifier.width(10.dp))
                // Hoisted above Column: also the Switch's contentDescription below.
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
                    onCheckedChange = { onToggle(acc, it) },
                    modifier = Modifier.semantics { contentDescription = accountTitle }
                )
            }

            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // A disabled account (issue #546) never shows Online/Offline registration
                // wording: it is not a registration failure, and any stale detail is dropped.
                val detailText = if (!acc.enabled) {
                    stringResource(R.string.reg_disabled)
                } else buildString {
                    append(stringResource(state.labelRes))
                    if (!status?.detail.isNullOrBlank()) {
                        append(" • ")
                        // Issue #625: a date-shaped failure detail renders the
                        // localized clock-skew hint with the underlying short
                        // error instead of the bare TLS error.
                        val detail = status!!.detail
                        if (CertDateClockSkew.isClockSkewText(detail)) {
                            append(stringResource(R.string.cert_date_wrong))
                            append(" (")
                            append(detail)
                            append(")")
                        } else {
                            append(detail)
                        }
                    }
                }
                Text(
                    text = detailText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                registrationIssueWithFill(LocalContext.current, acc, status)?.let { holder ->
                    ProviderIssueInfoButton(
                        onClick = { onProviderIssue?.invoke(holder) },
                        contentDescription = stringResource(R.string.provider_issue_info),
                        testTag = "provider_issue_info_registration_card"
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
            registrationIssueWithFill(LocalContext.current, acc, status)?.let { holder ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.provider_refusal_attribution, holder.issue.provider),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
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
    SipEngineKind.entries.forEach { kind ->
        val available = kind in state.available
        val selected = (state.requested ?: state.active ?: defaultKind) == kind
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = available) { onSelect(kind) }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = selected,
                onClick = { onSelect(kind) },
                enabled = available,
                modifier = Modifier.testTag(if (kind == SipEngineKind.LINPHONE) "sip_engine_radio_linphone" else "sip_engine_radio_baresip")
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = sipEngineLabel(kind),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium
                )
                if (!available) {
                    Text(
                        text = stringResource(R.string.sip_engine_unavailable_option),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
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

/**
 * PROVIDER-REJECT: reusable provider-issue presentation for a registration
 * refusal on a provider-specific line (voip.ms classifier). Provider words =
 * the registration detail's verbatim SIP code+phrase; the app-added Tailscale
 * remedy suffix (LinphoneEngine.kt:2600) is not provider wording and is
 * stripped for the sheet. Unknown provider / clock-skew TLS detail -> null.
 * Returns the issue together with its support-message fill (single source of
 * gates for the card affordance and the hosted sheet).
 */
private fun registrationIssueWithFill(context: Context, acc: SipAccount, status: AccountStatus?): ProviderIssueWithFill? {
    val detail = status?.detail ?: return null
    if (detail.isBlank()) return null
    if (CertDateClockSkew.isClockSkewText(detail)) return null
    if (!SipCallTransitions.isAudioOnlyProviderDomain(acc.domain)) return null
    val rows = loadProviderIssues(context)
    val row = providerIssueById(rows, "registration_refused") ?: return null
    if (row.provider != "voip.ms") return null
    val exactWords = detail.removeSuffix(REGISTRATION_REMEDY_SUFFIX)
    if (exactWords.isBlank()) return null
    val mine = "${acc.username}@${acc.domain}"
    val utc = ProviderIssueTime.utcStamp(System.currentTimeMillis())
    val issue = ProviderIssue(
        id = row.id,
        provider = row.provider,
        whereShows = row.whereShows,
        plainText = row.plainText,
        exactWords = listOf(exactWords),
        supportMessage = row.supportMessage,
        resultsPageAnchor = row.resultsPageAnchor,
        triggerWhen = row.triggerWhen,
        fallbackNote = row.fallbackNote
    )
    val fill = ProviderIssueFill(
        whatIdid = "set up my SIP line ${acc.effectiveLabel}",
        expected = "the line to register",
        exactlyHappened = "registration was refused",
        exactError = exactWords,
        callIdTimeUtc = utc,
        myNumber = mine,
        otherNumber = null,
        attachment = "n/a"
    )
    return ProviderIssueWithFill(issue, fill)
}

internal data class ProviderIssueWithFill(val issue: ProviderIssue, val fill: ProviderIssueFill)

/** App-added Tailscale remedy suffix appended by registrationFailureDetail (engineFull LinphoneEngine.kt:2600). */
private const val REGISTRATION_REMEDY_SUFFIX =
    " (Enable Route via built-in Tailscale for this account)"
