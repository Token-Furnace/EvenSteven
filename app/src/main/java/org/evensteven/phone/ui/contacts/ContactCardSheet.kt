package org.evensteven.phone.ui.contacts

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.ContactsContract
import android.text.format.DateFormat
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Message
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.data.SystemCallLogMapper
import org.evensteven.phone.data.ambiguousContact
import org.evensteven.phone.data.homeCountryOn
import org.evensteven.phone.model.CallIdentityMatcher
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.ui.CallHistoryIndicator
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.screening.CountryPhoneReader
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.model.registrationStateLabelRes
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam
import org.evensteven.phone.ui.dialpad.LineAvailability
import org.evensteven.phone.ui.dialpad.LineUnavailableCause
import org.evensteven.phone.ui.isolateLtr
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A card opened from history knows its line. A saved national contact may not. */
internal fun contactCardState(
    contact: DeviceContact,
    lines: AvailableLinesSnapshot,
    recentHistory: List<UnifiedCallRecord>,
): ContactCardUiState {
    val source = contact.sourceCall
    val origin = source?.homeCountryOn(lines.sims)
    val ambiguous = origin == null && ambiguousContact(contact.number, lines.sims.map { it.homeCountry }.toSet())
    return ContactCardPresentation.from(contact, lines, recentHistory) { number, row ->
        if (SystemCallLogMapper.isHiddenNumber(row.remoteNumber)) return@from false
        if (ambiguous) return@from row.uniqueKey == source?.uniqueKey
        val region = row.homeCountryOn(lines.sims)
        val target = CountryPhoneReader.internationalDigits(number, if (source == null) region else origin)
        val incoming = CountryPhoneReader.internationalDigits(row.remoteNumber, region)
        if (target != null && incoming != null) target == incoming
        else CallIdentityMatcher.match(number, row.remoteNumber)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactCardSheet(
    contact: GroupedContact,
    lines: AvailableLinesSnapshot,
    emergencyDetector: EmergencyNumberDetector,
    recentHistory: List<UnifiedCallRecord>,
    onCallDefault: (DeviceContact) -> Unit,
    onCallViaLine: (CallLineId, DeviceContact) -> Unit,
    onOpenInDialpad: (DeviceContact) -> Unit,
    onAddToFavorites: (DeviceContact) -> Unit,
    onDismiss: () -> Unit,
    // #834 (DESIGN-C 3.4): the exact row that opened this card (fixes the
    // record loss on the matched-contact path), which call ids have a
    // persisted transcript, and the viewer callback. Defaulted so existing
    // call sites and previews stay unchanged.
    detailsRecord: UnifiedCallRecord? = null,
    transcriptCallIds: Set<Long> = emptySet(),
    onViewTranscript: (UnifiedCallRecord) -> Unit = {},
    eventsSink: EvenStevenEventSinkSeam,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val dateFormat = remember(context) {
        val pattern = if (DateFormat.is24HourFormat(context)) "dd MMM, HH:mm" else "dd MMM, h:mm a"
        SimpleDateFormat(pattern, Locale.getDefault())
    }

    // #1382 grouped card: the presentation layer stays single-number, so the
    // card resolves its primary (default) number once and drives every existing
    // single-contact action through it; the per-number rows below carry their
    // own chosen DeviceContact.
    val primaryNumber = contact.defaultNumber ?: contact.numbers.firstOrNull()
    val primary = remember(contact, primaryNumber) {
        DeviceContact(
            id = primaryNumber?.id ?: contact.id,
            name = contact.name.ifBlank { primaryNumber?.name.orEmpty() },
            number = primaryNumber?.number.orEmpty(),
            photoUri = contact.photoUri?.takeIf(String::isNotBlank) ?: primaryNumber?.photoUri,
            contactId = contact.contactId ?: primaryNumber?.contactId,
            digitsOnly = primaryNumber?.digitsOnly.orEmpty(),
            t9Name = DeviceContact.toT9Key(contact.name),
            sourceCall = primaryNumber?.sourceCall,
            numberTypeLabel = primaryNumber?.numberTypeLabel,
            isDefaultNumber = true
        )
    }

    // Pure presentation state: history lookup, line options and edit mode are
    // derived without Android/Compose (see ContactCardPresentation). Platform
    // effects (intents, clipboard, photo IO, toasts) stay below at this boundary.
    val uiState = remember(primary, lines, recentHistory) {
        contactCardState(primary, lines, recentHistory)
    }
    val editAction = remember(primary) { ContactActionMapping.editAction(primary) }

    // #750: default call enablement/grey reason from the dialpad dual rule (live lines).
    val defaultCall = ContactCardAvailability.defaultCall(primary.number, lines, emergencyDetector)

    // #834: a transcript is offered only for a SIP record with a persisted
    // local row that the repository reports as having transcript data.
    val hasTranscript: (UnifiedCallRecord) -> Boolean = { rec ->
        rec.transportType == CallTransportType.SIP &&
            rec.localDbId?.let { it in transcriptCallIds } == true
    }

    val photoBitmap by produceState<ImageBitmap?>(initialValue = null, key1 = primary.photoUri) {
        value = withContext(Dispatchers.IO) {
            if (!uiState.hasPhotoUri) null else primary.photoUri?.let { uriStr ->
                runCatching {
                    context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                        BitmapFactory.decodeStream(stream)?.asImageBitmap()
                    }
                }.getOrNull()
            }
        }
    }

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
            // Avatar
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(88.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    val bmp = photoBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Text(
                            text = uiState.initialChar,
                            // Typography token (a11y fixed-font-size rule):
                            // bodyLarge.copy preserves the previous 36.sp
                            // glyph size and Medium weight exactly.
                            style = MaterialTheme.typography.bodyLarge.copy(
                                fontSize = 36.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            Text(
                text = uiState.displayName,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(Modifier.height(4.dp))

            Text(
                text = uiState.displayNumber,
                style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(Modifier.height(10.dp))

            val isEdit = uiState.editMode == ContactEditMode.EDIT_EXISTING
            // #1382: the edit handoff needs a provider contact id; SIM/standalone
            // rows (null id) hide it instead of guessing an insert target.
            if (contact.contactId != null) {
            FilledTonalButton(
                onClick = {
                    val intent = when (val action = editAction) {
                        is ContactEditAction.EditExisting -> {
                            val uri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, action.contactId)
                            Intent(Intent.ACTION_EDIT).apply {
                                setDataAndType(uri, ContactsContract.Contacts.CONTENT_ITEM_TYPE)
                                putExtra("finishActivityOnSaveCompleted", true)
                            }
                        }
                        is ContactEditAction.AddNew -> {
                            Intent(ContactsContract.Intents.Insert.ACTION).apply {
                                type = ContactsContract.RawContacts.CONTENT_TYPE
                                putExtra(ContactsContract.Intents.Insert.PHONE, action.phone)
                                action.name?.let { putExtra(ContactsContract.Intents.Insert.NAME, it) }
                                putExtra("finishActivityOnSaveCompleted", true)
                            }
                        }
                    }
                    runCatching { context.startActivity(intent) }
                }
            ) {
                Icon(
                    imageVector = if (isEdit) Icons.Rounded.Edit else Icons.Rounded.PersonAdd,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        if (isEdit) R.string.contact_action_edit else R.string.contact_action_add
                    )
                )
            }
            }

            Spacer(Modifier.height(16.dp))

            // Quick Action Row: Call / SMS / Dialpad / Copy / Favorite
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                ContactActionCircle(
                    icon = Icons.Rounded.Call,
                    label = stringResource(R.string.call),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    enabled = defaultCall.enabled,
                    reason = contactLineReason(defaultCall.reason),
                    onClick = { onCallDefault(primary) },
                    testTag = "contact_card_action_call"
                )
                ContactActionCircle(
                    icon = Icons.AutoMirrored.Rounded.Message,
                    label = stringResource(R.string.contact_action_sms),
                    onClick = {
                        runCatching {
                            val sms = ContactActionMapping.smsAction(primary)
                            val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(sms.number)}"))
                            context.startActivity(smsIntent)
                        }
                    },
                    testTag = "contact_card_action_message"
                )
                ContactActionCircle(
                    icon = Icons.Rounded.Dialpad,
                    label = stringResource(R.string.dialpad_desc),
                    onClick = { onOpenInDialpad(primary) },
                    testTag = "contact_card_action_dialpad"
                )
                ContactActionCircle(
                    icon = Icons.Rounded.ContentCopy,
                    label = stringResource(R.string.contact_action_copy),
                    onClick = {
                        val copy = ContactActionMapping.copyAction(primary)
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText(copy.label, copy.number))
                        val copied = context.getString(R.string.contact_number_copied)
                        Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                        eventsSink.text(kind = "toast", text = copied)
                    },
                    testTag = "contact_card_action_copy"
                )
                ContactActionCircle(
                    icon = Icons.Rounded.StarBorder,
                    label = stringResource(R.string.tab_favorites),
                    onClick = {
                        onAddToFavorites(primary)
                        val added = context.getString(R.string.add_to_favorites)
                        Toast.makeText(context, added, Toast.LENGTH_SHORT).show()
                        eventsSink.text(kind = "toast", text = added)
                    },
                    testTag = "contact_card_action_favorite"
                )
            }

            // #1382 grouped card step 1: one row per number, call/text per
            // chosen DeviceContact reusing the card's existing action patterns.
            contact.numbers.forEachIndexed { index, number ->
                // #750: the dialpad default-call rule greys this number's call
                // button before the tap (offline SIP / no-service SIM included).
                val numberCall = ContactCardAvailability.defaultCall(number.number, lines, emergencyDetector)
                val numberReason = contactLineReason(numberCall.reason)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                        .testTag("contact_card_number_row_$index"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = number.numberTypeLabel?.let { "$it · ${number.number}" }
                                ?: number.number,
                            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!numberCall.enabled && numberReason != null) {
                            Text(
                                text = numberReason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.semantics(mergeDescendants = true) {
                                    contentDescription = numberReason
                                    liveRegion = LiveRegionMode.Polite
                                }
                            )
                        }
                    }
                    IconButton(
                        enabled = numberCall.enabled,
                        onClick = { onCallDefault(number) },
                        modifier = Modifier.testTag("contact_card_number_call_$index")
                    ) {
                        Icon(
                            Icons.Rounded.Call,
                            contentDescription = if (numberCall.enabled) {
                                stringResource(R.string.call)
                            } else {
                                numberReason ?: stringResource(R.string.call)
                            },
                            tint = if (numberCall.enabled) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                    IconButton(
                        onClick = {
                            runCatching {
                                val sms = ContactActionMapping.smsAction(number)
                                val smsIntent = Intent(
                                    Intent.ACTION_SENDTO,
                                    Uri.parse("smsto:${Uri.encode(sms.number)}")
                                )
                                context.startActivity(smsIntent)
                            }
                        },
                        modifier = Modifier.testTag("contact_card_number_message_$index")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Message,
                            contentDescription = stringResource(R.string.contact_action_sms),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
            contact.emails.forEachIndexed { index, email ->
                Text(
                    text = email,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .testTag("contact_card_email_$index")
                )
            }

            // Direct Call via Specific Line (SIM / SIP)
            if (uiState.showLineSection) {
                Spacer(Modifier.height(20.dp))
                HorizontalDivider()
                Spacer(Modifier.height(14.dp))

                Text(
                    text = stringResource(R.string.contact_call_via_section),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    uiState.lineOptions.filter { it.kind == ContactLineKind.SIM }.forEachIndexed { simIndex, sim ->
                        // #750: a line that cannot place a call is grey with a short
                        // reason; a tap starts no call and opens no dialog.
                        val lineAvailability = ContactCardAvailability.line(lines, sim.lineId)
                        val lineEnabled = lineAvailability.enabled
                        val lineReason = contactLineReason(lineAvailability)
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (lineEnabled) {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .testTag("contact_card_sim_line_$simIndex")
                                .clickable(
                                    enabled = lineEnabled,
                                    onClick = { if (lineEnabled) onCallViaLine(sim.lineId, primary) }
                                )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.SimCard,
                                    contentDescription = null,
                                    tint = if (lineEnabled) {
                                        Color(0xFF1E8E3E)
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = sim.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = if (lineEnabled) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    sim.subtitle?.let { phoneNumber ->
                                        Text(
                                            text = phoneNumber,
                                            style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (!lineEnabled) {
                                        Text(
                                            text = lineReason
                                                ?: stringResource(R.string.dialpad_sim_absent, sim.title),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.semantics(mergeDescendants = true) {
                                                liveRegion = LiveRegionMode.Polite
                                            }
                                        )
                                    }
                                }
                                Icon(
                                    Icons.Rounded.Call,
                                    contentDescription = null,
                                    tint = if (lineEnabled) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }

                    uiState.lineOptions.filter { it.kind == ContactLineKind.SIP }.forEachIndexed { sipIndex, sip ->
                        // #750: same grey/reason rule as the SIM rows and the dialpad.
                        val sipAvailability = ContactCardAvailability.line(lines, sip.lineId)
                        val sipEnabled = sipAvailability.enabled
                        val sipReason = contactLineReason(sipAvailability)
                        val dotColor = if (sipEnabled) {
                            when (sip.registrationState) {
                                RegistrationState.REGISTERED -> Color(0xFF34A853)
                                RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                                RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                                RegistrationState.UNREGISTERED -> MaterialTheme.colorScheme.outline
                                null -> MaterialTheme.colorScheme.outline
                            }
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        }
                        val registrationLabel = sip.registrationState?.let { stringResource(registrationStateLabelRes(it.labelKey)) }
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (sipEnabled) {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .testTag("contact_card_sip_line_$sipIndex")
                                .clickable(
                                    enabled = sipEnabled,
                                    onClick = { if (sipEnabled) onCallViaLine(sip.lineId, primary) }
                                )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.AlternateEmail,
                                    contentDescription = null,
                                    tint = if (sipEnabled) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = sip.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = if (sipEnabled) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (registrationLabel != null) "${sip.sipAddress.orEmpty()} • $registrationLabel" else sip.sipAddress.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (!sipEnabled) {
                                        Text(
                                            text = sipReason
                                                ?: stringResource(R.string.dialpad_sim_absent, sip.title),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.semantics(mergeDescendants = true) {
                                                liveRegion = LiveRegionMode.Polite
                                            }
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                )
                                Spacer(Modifier.width(10.dp))
                                Icon(
                                    Icons.Rounded.Call,
                                    contentDescription = null,
                                    tint = if (sipEnabled) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }

            // #834: the call this card was opened from, pinned above the
            // history list with its transcript viewer (DESIGN-C 3.4).
            val pinnedRecord = detailsRecord?.takeIf(hasTranscript)
            if (pinnedRecord != null) {
                Spacer(Modifier.height(18.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.transcript_this_call),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onViewTranscript(pinnedRecord) }
                        .testTag("contact_pinned_transcript")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = pinnedRecord.remoteName.ifBlank { pinnedRecord.remoteNumber }
                                .ifBlank { stringResource(R.string.history_unknown) },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = stringResource(R.string.transcript_view_action),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // Recent calls with this contact
            if (uiState.history.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.tab_recents),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                uiState.history.forEach { entry ->
                    val rec = entry.record
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CallHistoryIndicator(rec.direction, Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(
                                R.string.line_status_format,
                                rec.lineLabel,
                                dateFormat.format(Date(rec.timestampMs))
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        if (entry.showDuration) {
                            Text(
                                text = stringResource(R.string.duration_seconds_short, rec.durationSec),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // #834: per-history-entry transcript viewer, same gate
                        // as the pinned block (DESIGN-C 3.4).
                        if (hasTranscript(rec)) {
                            TextButton(
                                onClick = { onViewTranscript(rec) },
                                modifier = Modifier.testTag("contact_history_transcript")
                            ) {
                                Text(
                                    text = stringResource(R.string.transcript_view_action),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
            }
            // #833 raw cause chain section for a failed source call (details):
            // main reason line exactly as reported + small code line under it,
            // then labelled raw chain fields for every received field.
            // #1382 grouped card: the failed source call rides one of the
            // person's numbers; the first number carrying failure fields wins.
            contact.numbers
                .firstNotNullOfOrNull { it.sourceCall?.takeIf { rec -> rec.failureFields != null } }
                ?.let { failed ->
                val fields = failed.failureFields
                val transport = failed.transportType
                Spacer(Modifier.height(18.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.cause_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                val (mainReason, smallReason) = CallFailureDisplay.lines(
                    fields, transport, org.evensteven.phone.ui.callFailureWords(LocalContext.current)
                )
                Text(
                    text = mainReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                smallReason?.let { code ->
                    Text(
                        text = code,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                FailureCauseRow(R.string.cause_label_telecom_code, fields?.telecomCode?.toString())
                FailureCauseRow(R.string.cause_label_telecom_label, fields?.telecomLabel)
                FailureCauseRow(R.string.cause_label_telecom_description, fields?.telecomDescription)
                FailureCauseRow(R.string.cause_label_telecom_reason, fields?.telecomReason)
                FailureCauseRow(R.string.cause_label_telephony_cause, fields?.telephonyCause?.toString())
                FailureCauseRow(R.string.cause_label_precise_cause, fields?.preciseCause?.toString())
                FailureCauseRow(R.string.cause_label_ims_code, fields?.imsCode?.toString())
                FailureCauseRow(R.string.cause_label_ims_extra, fields?.imsExtra?.toString())
                FailureCauseRow(R.string.cause_label_ims_extra_text, fields?.imsExtraText)
                FailureCauseRow(R.string.cause_label_sip_status, fields?.sipStatus?.toString())
                FailureCauseRow(R.string.cause_label_sip_phrase, fields?.sipPhrase)
                FailureCauseRow(R.string.cause_label_reason_protocol, fields?.sipReasonProtocol)
                FailureCauseRow(R.string.cause_label_reason_cause, fields?.sipReasonCause?.toString())
                // Peer Reason header text, quoted, labelled as received where received.
                fields?.sipReasonText?.let { text ->
                    FailureCauseRow(R.string.cause_label_reason_text, "\"$text\"")
                }
            }
        }
    }
}

/**
 * #750: formats a line availability with the exact dialpad templates
 * (DialpadSheet reasonText mapping), so the card's short reason matches the
 * dialpad wording for the same line/cause. Returns null when enabled or absent.
 */
@Composable
private fun contactLineReason(availability: LineAvailability?): String? {
    if (availability == null || availability.enabled) return null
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

@Composable
private fun ContactActionCircle(
    icon: ImageVector,
    label: String,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    enabled: Boolean = true,
    reason: String? = null,
    onClick: () -> Unit,
    testTag: String? = null
) {
    val grey = !enabled
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.width(62.dp)
    ) {
        Surface(
            shape = CircleShape,
            color = if (grey) MaterialTheme.colorScheme.surfaceContainerHighest else containerColor,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
                .clickable(enabled = enabled, onClick = onClick)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = label,
                    tint = if (grey) MaterialTheme.colorScheme.onSurfaceVariant else contentColor,
                    modifier = Modifier.size(22.dp)
                )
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
        if (reason != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = reason,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics(mergeDescendants = true) {
                    contentDescription = reason
                    liveRegion = LiveRegionMode.Polite
                }
            )
        }
    }
}

/**
 * #833: one labelled raw cause-chain row ("Label: value"). Emits nothing for
 * blank values so only received fields are rendered; the section-level main
 * line with no reported reason text is "Call not connected" with the code
 * line underneath, never the bare code as main.
 */
@Composable
private fun FailureCauseRow(@StringRes labelRes: Int, value: String?) {
    if (value.isNullOrBlank()) return
    Text(
        text = stringResource(R.string.label_value_format, stringResource(labelRes), value),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}
