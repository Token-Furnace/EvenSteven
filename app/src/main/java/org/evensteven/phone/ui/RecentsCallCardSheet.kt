package org.evensteven.phone.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Message
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.model.CallIdentityMatcher
import org.evensteven.phone.model.ContactMatch
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.model.callDirectionLabelRes
import org.evensteven.phone.model.screenedRowText
import org.evensteven.phone.model.callOutcomeLabelRes
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.model.resolveLegacy
import org.evensteven.phone.routing.SipTarget
import org.evensteven.phone.ui.contacts.ContactActionMapping
import org.evensteven.phone.ui.contacts.ContactEditAction
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.ui.dialpad.LineAvailability
import org.evensteven.phone.ui.dialpad.LineUnavailableCause
import org.evensteven.phone.ui.dialpad.dialpadDualAvailability
import org.evensteven.phone.ui.dialpad.dialpadDualCallButtonState
import org.evensteven.phone.ui.dialpad.dialpadReasonFor
import org.evensteven.phone.ui.dialpad.sipLineAvailability
import org.evensteven.phone.ui.dialpad.simLineAvailability
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Call card for one Recents row (#846): everything behind the row's single
 * press. Follows ContactCardSheet's ModalBottomSheet precedent. The record's
 * own fields render as received; a failed call's reason pair (#833 card-reason)
 * comes from the row's own source below Direction.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecentsCallCardSheet(
    record: UnifiedCallRecord,
    contacts: List<DeviceContact>,
    availableLines: AvailableLinesSnapshot,
    /** #750: emergency detector, so the dialpad's emergency exception applies here too. */
    isEmergencyNumber: (String) -> Boolean = { false },
    onCallBack: () -> Unit,
    onStar: () -> Unit,
    /** Whether this caller's number is on the block list; null when it has no number to block. */
    blocked: Boolean?,
    /** Blocks the number, or allows it again when it is blocked. */
    onSetBlocked: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    // #834: opens the stored transcript of this call; null when the call has none.
    onViewTranscript: (() -> Unit)? = null,
    // #1293: sets (blank removes) the personal label for this number; null
    // hides the label affordance. The host owns the write (repo.setLabel).
    onSetLabel: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val dateTimeFormat = remember { SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()) }
    val directionWord = stringResource(callDirectionLabelRes(record.direction.labelKey))
    val resultWord = context.screenedRowText(record)
        ?: callOutcomeLabelRes(record.outcome.labelKey)?.let { stringResource(it) }
    // #833 card-reason: the failed call's reason pair from the row's own source
    // (CallFailureDisplay.lines on the captured cause chain, same translated
    // words as the row) - null when the call did not fail keeps the card unchanged.
    val failureWords = callFailureWords(context)
    val failureLines = record.failureFields?.let {
        CallFailureDisplay.lines(it, record.transportType, failureWords)
    }
    // #1293: personal label (imported-history annotation) shown in full here
    // and editable via the restored dialog; eligible numbers only.
    val personalLabel = recentPersonalLabel(record)
    val labelEligible = personalLabelEligible(record)
    var showLabelDialog by remember(record.uniqueKey) { mutableStateOf(false) }
    val contactMatch = remember(record, contacts) { CallIdentityMatcher.contactFor(record, contacts) }
    val existingContact = (contactMatch as? ContactMatch.Unique)?.contact
    val contactName = existingContact?.name?.takeIf { it.isNotBlank() && it != record.remoteName }

    // #750: one rule with the dialpad. When no line can place the call the
    // call-back is greyed with a reason (no tap, no dialog); otherwise it keeps
    // its normal enabled behaviour.
    val callBackRule = recentsCallBackRule(
        record = record,
        lines = availableLines,
        isEmergency = isEmergencyNumber(record.remoteNumber)
    )
    val callBackReason = callBackRule.reason?.let { availability -> recentsReasonText(availability) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = record.remoteName.ifBlank { record.remoteNumber }
                    .ifBlank { stringResource(R.string.history_unknown) },
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            contactName?.let { name ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.recents_call_card_contact_name, name),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            val numberLine = record.remoteNumber.ifBlank { record.remoteName }
            if (numberLine.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = numberLine,
                    style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))

            Column(modifier = Modifier.fillMaxWidth()) {
                detailRow(
                    label = stringResource(R.string.recents_call_card_line),
                    value = record.lineLabel.ifBlank { "-" }
                )
                // #1293: the personal label in full (detailRow ellipsizes to
                // one line; the card is where the whole label belongs).
                personalLabel?.let { label ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.caller_label_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                detailRow(
                    label = stringResource(R.string.recents_call_card_direction),
                    value = directionWord
                )
                // #833 card-reason: same two lines as the row, from the row's
                // own source below Direction; nothing when the call did not
                // fail (no Reason entry, no false warning). No new wording.
                failureLines?.let { lines ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = lines.main,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    lines.small?.let { code ->
                        Text(
                            text = code,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                resultWord?.let { word ->
                    detailRow(
                        label = stringResource(R.string.recents_call_card_result),
                        value = word
                    )
                }
                detailRow(
                    label = stringResource(R.string.recents_call_card_time),
                    value = dateTimeFormat.format(Date(record.timestampMs))
                )
                if (record.durationSec > 0) {
                    detailRow(
                        label = stringResource(R.string.recents_call_card_duration),
                        value = stringResource(R.string.duration_seconds_short, record.durationSec)
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))

            FilledTonalButton(
                onClick = {
                    onDismiss()
                    addEditContact(context, record, contacts, existingContact)
                },
                modifier = Modifier.fillMaxWidth().testTag("recents_call_card_contact_action")
            ) {
                Icon(
                    imageVector = if (existingContact != null) Icons.Rounded.Edit else Icons.Rounded.PersonAdd,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        if (existingContact != null) R.string.contact_action_view_edit
                        else R.string.contact_action_add
                    )
                )
            }

            Spacer(Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                CardActionCircle(
                    icon = Icons.Rounded.Call,
                    label = stringResource(R.string.call_back),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    enabled = callBackRule.enabled,
                    reason = callBackReason,
                    onClick = {
                        onDismiss()
                        onCallBack()
                    },
                    testTag = "recents_call_card_call_back"
                )
                CardActionCircle(
                    icon = Icons.AutoMirrored.Rounded.Message,
                    label = stringResource(R.string.contact_action_sms),
                    onClick = {
                        onDismiss()
                        runCatching {
                            val sms = ContactActionMapping.smsAction(
                                DeviceContact(id = "card", name = "", number = record.remoteNumber)
                            )
                            val smsIntent = Intent(
                                Intent.ACTION_SENDTO,
                                Uri.parse("smsto:${Uri.encode(sms.number)}")
                            )
                            context.startActivity(smsIntent)
                        }
                    },
                    testTag = "recents_call_card_message"
                )
                CardActionCircle(
                    icon = Icons.Rounded.ContentCopy,
                    label = stringResource(R.string.contact_action_copy),
                    onClick = {
                        val copy = ContactActionMapping.copyAction(
                            DeviceContact(id = "card", name = "", number = record.remoteNumber)
                        )
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText(copy.label, copy.number))
                        Toast.makeText(
                            context,
                            context.getString(R.string.contact_number_copied),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    testTag = "recents_call_card_copy"
                )
                CardActionCircle(
                    icon = Icons.Rounded.StarBorder,
                    label = stringResource(R.string.add_to_favorites),
                    onClick = {
                        onStar()
                        Toast.makeText(
                            context,
                            context.getString(R.string.add_to_favorites),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    testTag = "recents_call_card_star"
                )
            }

            Spacer(Modifier.height(12.dp))
            // #834: transcript entry point kept when the Recents row tap was
            // replaced by the single-press call card (#846).
            onViewTranscript?.let { viewTranscript ->
                FilledTonalButton(
                    onClick = viewTranscript,
                    modifier = Modifier.fillMaxWidth().testTag("recents_call_card_transcript")
                ) {
                    Text(stringResource(R.string.transcript_view_action))
                }
                Spacer(Modifier.height(8.dp))
            }
            blocked?.let {
                OutlinedButton(
                    onClick = { onSetBlocked(!it) },
                    modifier = Modifier.fillMaxWidth().testTag("recents_call_card_block")
                ) {
                    Text(stringResource(if (it) R.string.screening_allow_number else R.string.screening_block_number))
                }
                Spacer(Modifier.height(8.dp))
            }
            // #1293: add/change/remove the personal label from the card
            // (the row dialog slot #846 removed; card is its home now).
            if (labelEligible && onSetLabel != null) {
                FilledTonalButton(
                    onClick = { showLabelDialog = true },
                    modifier = Modifier.fillMaxWidth().testTag("recents_call_card_label_action")
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(
                            if (personalLabel != null) R.string.caller_label_edit_title
                            else R.string.caller_label_add_title
                        )
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
            OutlinedButton(
                onClick = {
                    onDelete()
                },
                modifier = Modifier.fillMaxWidth().testTag("recents_call_card_delete")
            ) {
                Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.delete))
            }
        }
    }

    // #1293: restored from the pre-#846 row dialog; hosted by the card now.
    if (showLabelDialog && onSetLabel != null) {
        CallerLabelDialog(
            record = record,
            onSave = { label ->
                onSetLabel(label)
                showLabelDialog = false
            },
            onRemove = {
                onSetLabel("")
                showLabelDialog = false
            },
            onDismiss = { showLabelDialog = false }
        )
    }
}

/** Add/change/remove the personal label for [record]'s number (#1293, restored). */
@Composable
private fun CallerLabelDialog(
    record: UnifiedCallRecord,
    onSave: (String) -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit
) {
    var label by remember(record.uniqueKey) { mutableStateOf(record.personalLabel.orEmpty()) }
    val hasLabel = !record.personalLabel.isNullOrBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (hasLabel) R.string.caller_label_edit_title else R.string.caller_label_add_title
                )
            )
        },
        text = {
            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text(stringResource(R.string.caller_label_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("caller_label_field")
            )
        },
        confirmButton = {
            Button(
                enabled = label.isNotBlank(),
                onClick = { onSave(label.trim()) },
                modifier = Modifier.testTag("caller_label_save")
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (hasLabel) {
                    TextButton(
                        onClick = onRemove,
                        modifier = Modifier.testTag("caller_label_remove")
                    ) {
                        Text(stringResource(R.string.caller_label_remove))
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("caller_label_cancel")
                ) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    )
}

@Composable
private fun detailRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CardActionCircle(
    icon: ImageVector,
    label: String,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    enabled: Boolean = true,
    reason: String? = null,
    onClick: () -> Unit,
    testTag: String? = null
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.width(62.dp)
    ) {
        val greyColor = MaterialTheme.colorScheme.surfaceVariant
        val greyContent = MaterialTheme.colorScheme.onSurfaceVariant
        val contentDescription = if (enabled) label else "$label unavailable: ${reason ?: label}"
        Surface(
            shape = CircleShape,
            color = if (enabled) containerColor else greyColor,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
                .clickable(enabled = enabled, onClick = onClick)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = contentDescription,
                    tint = if (enabled) contentColor else greyContent,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else greyContent,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (!enabled) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = reason ?: label,
                style = MaterialTheme.typography.labelSmall,
                color = greyContent,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private data class RecentsCallBackRule(
    val enabled: Boolean,
    val reason: LineAvailability?
)

/** #750: the dialpad's own rule, applied to the recents call-back. */
private fun recentsCallBackRule(
    record: UnifiedCallRecord,
    lines: AvailableLinesSnapshot,
    isEmergency: Boolean
): RecentsCallBackRule {
    val isSipLikeInput = SipTarget.looksLikeSipTarget(record.remoteNumber)
    val directSim = lines.sims.singleOrNull()
    val directSip = lines.enabledSips.singleOrNull()
    val dual = dialpadDualAvailability(lines, directSim, directSip)
    val buttonState = dialpadDualCallButtonState(
        rawNumber = record.remoteNumber,
        lines = lines,
        isSipLikeInput = isSipLikeInput,
        isEmergencyNumber = isEmergency,
        selectedSim = directSim,
        selectedSip = directSip,
        refused = false
    )
    val reason = dialpadReasonFor(
        callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
        selectedLineId = record.lineId,
        selectedAvailability = recentsSelectedLineAvailability(record.lineId, lines),
        dualAvailability = dual,
        isSipLikeInput = isSipLikeInput,
        isEmergencyNumber = isEmergency
    )
    val enabled = buttonState.canCallSim || buttonState.canCallSip
    return RecentsCallBackRule(
        enabled = enabled,
        reason = if (enabled) null else reason?.takeIf { !it.enabled }
    )
}

/** The record's own line through the dialpad's per-line rules (legacy-aware). */
private fun recentsSelectedLineAvailability(
    lineId: CallLineId?,
    lines: AvailableLinesSnapshot
): LineAvailability? = when (lineId) {
    is CallLineId.Sim -> lines.findSim(lineId)?.let(::simLineAvailability)
    is CallLineId.LegacySim ->
        resolveLegacy(lineId, lines.sims.map { it.id })?.let { resolved ->
            lines.findSim(resolved)?.let(::simLineAvailability)
        }
    is CallLineId.Sip -> lines.findSip(lineId)?.let(::sipLineAvailability)
    null -> null
}

/** Same cause -> reason templates and fallback as DialpadSheet (one wording rule). */
@Composable
private fun recentsReasonText(availability: LineAvailability): String? {
    if (availability.enabled) return null
    val rawLabel = availability.label.ifBlank {
        when (availability.cause) {
            LineUnavailableCause.SIM_NO_SERVICE,
            LineUnavailableCause.SIM_AIRPLANE_MODE,
            LineUnavailableCause.SIM_ABSENT -> stringResource(R.string.sim_badge)
            else -> stringResource(R.string.sip_badge)
        }
    }
    val template = when (availability.cause) {
        LineUnavailableCause.SIP_NOT_REGISTERED -> R.string.dialpad_line_offline
        LineUnavailableCause.SIM_NO_SERVICE -> R.string.dialpad_sim_no_service
        LineUnavailableCause.SIM_AIRPLANE_MODE -> R.string.dialpad_sim_airplane
        LineUnavailableCause.SIM_ABSENT -> R.string.dialpad_sim_absent
        null -> R.string.dialpad_line_offline
    }
    return stringResource(template, isolateLtr(rawLabel.ifBlank { stringResource(R.string.select_line) }))
}

private fun addEditContact(
    context: Context,
    record: UnifiedCallRecord,
    contacts: List<DeviceContact>,
    existingContact: DeviceContact?
) {
    val contactId = existingContact?.contactId
    val intent = if (contactId != null) {
        val uri = ContentUris.withAppendedId(
            ContactsContract.Contacts.CONTENT_URI,
            contactId
        )
        Intent(Intent.ACTION_VIEW).apply { data = uri }
    } else {
        val action = ContactActionMapping.editAction(
            DeviceContact(
                id = "card",
                name = record.remoteName,
                number = record.remoteNumber
            )
        ) as? ContactEditAction.AddNew
        Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
            // Insert-or-edit is only offered for the item type (Android docs).
            type = ContactsContract.Contacts.CONTENT_ITEM_TYPE
            putExtra(ContactsContract.Intents.Insert.PHONE, action?.phone ?: record.remoteNumber)
            action?.name?.let { putExtra(ContactsContract.Intents.Insert.NAME, it) }
        }
    }
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(
            context,
            context.getString(R.string.contact_handoff_no_app),
            Toast.LENGTH_LONG
        ).show()
    }
}
