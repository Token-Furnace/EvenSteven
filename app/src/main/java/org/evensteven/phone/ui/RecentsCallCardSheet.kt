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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.model.CallIdentityMatcher
import org.evensteven.phone.model.ContactMatch
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.model.callDirectionLabelRes
import org.evensteven.phone.model.screenedRowText
import org.evensteven.phone.model.callOutcomeLabelRes
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.scamcheck.ScamCallCheck
import org.evensteven.phone.scamcallcheck.verifiedHomeCountryForLine
import org.evensteven.phone.ui.contacts.ContactActionMapping
import org.evensteven.phone.ui.contacts.ContactEditAction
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
    onCallBack: () -> Unit,
    onStar: () -> Unit,
    /** Whether this caller's number is on the block list; null when it has no number to block. */
    blocked: Boolean?,
    /** Blocks the number, or allows it again when it is blocked. */
    onSetBlocked: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    // #834: opens the stored transcript of this call; null when the call has none.
    onViewTranscript: (() -> Unit)? = null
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
    val contactMatch = remember(record, contacts) { CallIdentityMatcher.contactFor(record, contacts) }
    val existingContact = (contactMatch as? ContactMatch.Unique)?.contact
    val contactName = existingContact?.name?.takeIf { it.isNotBlank() && it != record.remoteName }
    // ES-PEI23 REPORT-ACTION: manual post-call report to ScamCallCheck. The URL
    // comes from the trusted fixed template only; eligibility reuses the shared
    // number-classification utils (engine slice facade ScamCallCheckNumbers).
    // The country is the per-line verified one; cross-SIM uncertain never sends.
    val reportHome = remember(context, record.lineId) { verifiedHomeCountryForLine(context, record.lineId) }
    val reportDigits = remember(record, reportHome) { scamCallCheckReportDigits(record, reportHome) }
    val reportUrl = remember(reportDigits) {
        reportDigits?.let { runCatching { org.evensteven.phone.scamcheck.ScamCallCheck.reportUrl(it) }.getOrNull() }
    }
    var showReportDialog by remember { mutableStateOf(false) }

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
                text = record.remoteName.ifBlank { record.remoteNumber },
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
            Spacer(Modifier.height(4.dp))
            Text(
                text = record.remoteNumber.ifBlank { record.remoteName },
                style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))

            Column(modifier = Modifier.fillMaxWidth()) {
                detailRow(
                    label = stringResource(R.string.recents_call_card_line),
                    value = record.lineLabel.ifBlank { "-" }
                )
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
            // ES-PEI23 REPORT-ACTION: manual, user-initiated report; separate
            // flow from the local block action above/below, own testTag. Hidden
            // for ineligible records (outgoing, anonymous/withheld, ambiguous,
            // non-dialable, emergency) via the shared classification utils.
            if (reportUrl != null) {
                OutlinedButton(
                    onClick = { showReportDialog = true },
                    modifier = Modifier.fillMaxWidth().testTag("recents_call_card_report_scamcallcheck")
                ) {
                    Text(stringResource(R.string.recents_call_card_report_scamcallcheck))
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
    if (showReportDialog && reportUrl != null && reportDigits != null) {
        ReportScamCallCheckDialog(
            digits = reportDigits,
            url = reportUrl,
            onOpen = { openScamCallCheckReport(context, reportUrl) },
            onDismiss = { showReportDialog = false }
        )
    }
}

@Composable
private fun ReportScamCallCheckDialog(
    digits: String,
    url: String,
    onOpen: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.recents_call_card_report_scamcallcheck)) },
        text = {
            Text(
                text = stringResource(R.string.report_scamcallcheck_affordance, digits)
            )
        },
        confirmButton = {
            TextButton(
                onClick = onOpen,
                modifier = Modifier.testTag("recents_call_card_report_open")
            ) {
                Text(stringResource(R.string.report_scamcallcheck_open))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("recents_call_card_report_cancel")
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

/** Opens [url] in the device browser only: ACTION_VIEW intent, nothing rendered in-app. */
private fun openScamCallCheckReport(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(
            context,
            context.getString(R.string.report_scamcallcheck_unavailable),
            Toast.LENGTH_LONG
        ).show()
    }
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
    onClick: () -> Unit,
    testTag: String? = null
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.width(62.dp)
    ) {
        Surface(
            shape = CircleShape,
            color = containerColor,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
                .clickable(onClick = onClick)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = label, tint = contentColor, modifier = Modifier.size(22.dp))
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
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

// ---------------------------------------------------------------------------
// ES-PEI23 REPORT-ACTION: eligibility via the shared single-writer helper
// ScamCallCheck (board-agreed names; template owned there, no duplicates here)
// ---------------------------------------------------------------------------

/**
 * Canonical international digits eligible for the manual ScamCallCheck report,
 * or null when the record must not offer the action (ES-PEI23 REPORT-ACTION).
 * DISABLED classes via the shared helper [ScamCallCheck] (single-writer, engine
 * slice): anonymous/withheld senders, ambiguous numbers, non-dialable numbers,
 * emergency numbers. SIP URIs never collapse to digits; outgoing records are
 * disabled. Saved/allowed classes stay offerable: manual user-initiated action.
 */
fun scamCallCheckReportDigits(record: UnifiedCallRecord, homeCountry: String?): String? {
    if (record.direction != CallDirection.INCOMING) return null
    val rawNumber = record.remoteNumber
    // Raw guard on the untrimmed number first: leading/trailing controls
    // (tab/newline/NUL) and other non-allowlisted characters must reject
    // before trim or normalization can collapse them into digits.
    if (ScamCallCheck.isNonDialable(rawNumber)) return null
    val number = rawNumber.trim()
    if (ScamCallCheck.isAnonymous(number)) return null
    if (ScamCallCheck.isAmbiguous(number, homeCountry)) return null
    val digits = ScamCallCheck.canonicalInternationalDigits(rawNumber, homeCountry) ?: return null
    val rawDigits = number.filter { it in '0'..'9' }
    if (ScamCallCheck.isEmergencyDigits(rawDigits, homeCountry) ||
        ScamCallCheck.isEmergencyDigits(digits, homeCountry)
    ) {
        return null
    }
    return digits
}

/** Trusted template owner is the shared helper ScamCallCheck.reportUrl (single-writer); hostile digits throw there and never build a URL. */
