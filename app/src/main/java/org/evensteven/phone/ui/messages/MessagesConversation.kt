package org.evensteven.phone.ui.messages

import org.evensteven.phone.sms.CarrierSmsHistoryHolder
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.EvenStevenApp
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.produceState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import android.content.Context
import androidx.compose.foundation.layout.ColumnScope
import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.messaging.ProviderMediaStore
import org.evensteven.phone.scamcheck.ScamCallCheck
import org.evensteven.phone.telecom.homeCountry

/** Registration dot color for the pure [RegistrationKind] (no model/Android-res dependency). */
@Composable
internal fun registrationKindColor(kind: RegistrationKind, errorColor: Color, outlineColor: Color): Color =
    when (kind) {
        RegistrationKind.REGISTERED -> Color(0xFF34A853)
        RegistrationKind.REGISTERING -> Color(0xFFFBBC04)
        RegistrationKind.ERROR -> errorColor
        RegistrationKind.UNREGISTERED -> outlineColor
    }

/**
 * Conversation rendering: header, optional offline [bannerText], divider, and the
 * message list. Takes only pure UI models/strings — no repo or SDK types.
 * Message order is exactly [items] order; [onRetry] acts on the long-pressed
 * item's raw body/id exactly as the original bubble retry did.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ColumnScope.ThreadConversation(
    title: String,
    headerSubtitle: String,
    registrationKind: RegistrationKind,
    bannerText: String?,
    canCall: Boolean,
    items: List<MessageItemUi>,
    /** Pieces of a long text are becoming one bubble: bubbles move and grow instead of jumping (#747). */
    rearranging: Boolean = false,
    listState: LazyListState,
    isOnline: Boolean,
    onCall: () -> Unit,
    onDeleteThread: () -> Unit,
    canDeleteThread: Boolean = true,
    threadKey: String = "",
    onLongPressMessage: (MessageItemUi) -> Unit,
    onRetryMessage: (MessageItemUi) -> Unit,
    onTapMessage: (MessageItemUi) -> Unit = {},
    picturesOf: @Composable (MessageItemUi) -> List<ProviderMediaStore.Item> = { emptyList() },
    warnBanner: String? = null
) {
    val statusDot = registrationKindColor(
        registrationKind,
        MaterialTheme.colorScheme.error,
        MaterialTheme.colorScheme.outline
    )
    // Issue #962: deleting the whole conversation is destructive, so the
    // header trash tap only opens a confirmation (mirrors the SIP line
    // delete in SipAccountCard); Cancel/dismiss never deletes.
    var showDeleteConfirm by remember { mutableStateOf(false) }

    // Thread Header
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(statusDot)
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = headerSubtitle,
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        IconButton(onClick = onCall, enabled = canCall) {
            Icon(Icons.Rounded.Call, contentDescription = stringResource(R.string.call))
        }
        if (canDeleteThread) {
            IconButton(
                onClick = { showDeleteConfirm = true },
                modifier = Modifier.testTag("messages_thread_header_delete_button")
            ) {
                Icon(
                    Icons.Rounded.Delete,
                    contentDescription = stringResource(R.string.delete),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }

    if (bannerText != null) {
        Spacer(Modifier.height(6.dp))
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.errorContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = bannerText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }
    if (warnBanner != null) {
        Spacer(Modifier.height(6.dp))
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.tertiaryContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = stringResource(R.string.spam_warning, warnBanner),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }

    Spacer(Modifier.height(8.dp))
    HorizontalDivider()

    // Messages List
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            // #973: the list takes only the space left, so the composer stays above the keyboard.
            .weight(1f, fill = false)
            .heightIn(max = 380.dp)
    ) {
        items(items, key = { it.stableKey }) { msg ->
            MessageBubble(
                item = msg,
                modifier = if (rearranging) Modifier.animateItem() else Modifier,
                growing = rearranging,
                isOnline = isOnline,
                onLongPress = { onLongPressMessage(msg) },
                onRetry = { onRetryMessage(msg) },
                onTap = { onTapMessage(msg) },
                pictures = picturesOf(msg)
            )
        }
    }

    if (showDeleteConfirm) {
        DeleteConversationConfirmDialog(
            conversationTitle = title,
            threadKey = threadKey,
            onConfirm = {
                showDeleteConfirm = false
                onDeleteThread()
            },
            onDismiss = { showDeleteConfirm = false }
        )
    }
}

/**
 * Issue #962: whole-conversation delete confirmation, shared by the sheet
 * header trash and the thread-list row trash. Mirrors the SIP line-delete
 * dialog (SipAccountCard): title/body name the consequence, Delete is
 * error-colored and explicit, Cancel/back/outside dismiss never deletes.
 */
@Composable
fun DeleteConversationConfirmDialog(
    conversationTitle: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    threadKey: String = ""
) {
    val context = LocalContext.current
    val carrier = threadKey.startsWith("carrier:") || threadKey.startsWith("mms:")
    val sim = carrier && threadKey != CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY
    // Null until counted; the dialog then still says that everything goes.
    val facts by produceState<DeleteFacts?>(null, threadKey) {
        value = withContext(Dispatchers.IO) { deleteFacts(context, threadKey) }
    }
    if (facts?.allowed == false) {
        // Without the default texting app role Android refuses the delete: say so, offer no Delete.
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.messages_delete_not_default_title)) },
            text = {
                Text(
                    stringResource(R.string.messages_delete_not_default_message, conversationTitle),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("messages_delete_not_default_cancel_button")
                ) { Text(stringResource(R.string.cancel)) }
            }
        )
        return
    }
    val count = facts?.count?.takeIf { it > 0 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.messages_delete_conversation_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.messages_delete_conversation_message, conversationTitle))
                if (count != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        pluralStringResource(R.plurals.messages_delete_conversation_count, count, count),
                        modifier = Modifier.testTag("messages_delete_conversation_count")
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(
                        if (sim) R.string.messages_delete_conversation_sim
                        else R.string.messages_delete_conversation_local
                    )
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = facts != null,
                modifier = Modifier.testTag("messages_delete_conversation_confirm_button")
            ) {
                Text(
                    if (count == null) stringResource(R.string.delete)
                    else pluralStringResource(R.plurals.messages_delete_conversation_confirm, count, count),
                    color = MaterialTheme.colorScheme.error
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("messages_delete_conversation_cancel_button")
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

/** What the delete dialog says: how many messages, and whether Android lets us delete them. */
private data class DeleteFacts(val count: Int?, val allowed: Boolean)

/** Blocking: off the main thread only. */
private fun deleteFacts(context: Context, threadKey: String): DeleteFacts? = runCatching {
    if (threadKey.startsWith("carrier:") || threadKey.startsWith("mms:")) {
        DeleteFacts(
            CarrierSmsHistoryHolder.threadSize(context, threadKey),
            CarrierSmsHistoryHolder.canDelete(context)
        )
    } else {
        val app = context.applicationContext as EvenStevenApp
        DeleteFacts(app.voipMessageRepository.getMessagesForThread(threadKey, Int.MAX_VALUE).size, true)
    }
}.getOrNull()

/** Plain localized sentence for internal provider category codes; stored sentences pass through (#1145 signature 4). */
@Composable
private fun providerDetailText(item: MessageItemUi, detail: String): String = when (item.visibleErrorDetailKind) {
    ProviderDetailKind.SEND_ERROR -> stringResource(R.string.msg_err_send_error)
    ProviderDetailKind.NO_SOURCE -> stringResource(R.string.msg_err_no_source)
    ProviderDetailKind.RELAY_REFUSED -> stringResource(R.string.msg_err_relay_refused)
    ProviderDetailKind.RELAY_AUTH_REFUSED -> stringResource(R.string.msg_err_relay_auth)
    ProviderDetailKind.PICTURE_NOT_READY -> stringResource(R.string.msg_err_picture_not_ready)
    ProviderDetailKind.RAW -> detail
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    item: MessageItemUi,
    isOnline: Boolean,
    onLongPress: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    growing: Boolean = false,
    onTap: () -> Unit = {},
    pictures: List<ProviderMediaStore.Item> = emptyList()
) {
    val view = LocalView.current
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = if (item.isOutgoing) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (item.isOutgoing) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            modifier = Modifier
                .testTag("message_bubble")
                .widthIn(max = 280.dp)
                .clip(RoundedCornerShape(16.dp))
                .then(if (growing) Modifier.animateContentSize() else Modifier)
                .combinedClickable(
                    onClick = onTap,
                    onLongClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        onLongPress()
                    }
                )
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                item.id.takeIf { it.startsWith("mms:") }?.substringAfterLast(':')?.toLongOrNull()?.takeIf { it > 0 }?.let { part ->
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    var viewerPart by remember(part) { mutableStateOf<Long?>(null) }
                    var decodeAttempted by remember(part) { mutableStateOf(false) }
                    val picture by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, part) {
                        val decoded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            decodeBoundedUri(ctx, android.net.Uri.parse("content://mms/part/$part"))
                        }
                        value = decoded
                        decodeAttempted = true
                    }
                    val partInfoRes by androidx.compose.runtime.produceState<Pair<String?, Boolean>?>(null, part) {
                        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val ct = partInfo(ctx, part).first
                            ct to true
                        }
                    }
                    val partCt = partInfoRes?.first
                    val partInfoSettled = partInfoRes?.second == true
                    val videoPart = partCt?.startsWith("video/") == true
                    if (picture == null && decodeAttempted && !item.id.endsWith(":pending") && partInfoSettled) {
                        if (videoPart) {
                            VideoAttachmentRow(part, partCt ?: "video/*", Modifier.testTag("message_video_attachment"))
                        } else {
                            PictureUnavailableRow(Modifier.testTag("message_picture_unavailable"))
                        }
                    } else {
                        picture?.let { bmp ->
                            androidx.compose.foundation.Image(
                                bitmap = bmp,
                                contentDescription = stringResource(R.string.messages_mms_picture_description, bmp.width, bmp.height),
                                Modifier
                                    .testTag(if (videoPart) "message_video_thumbnail" else "message_picture")
                                    .widthIn(max = 240.dp)
                                    .clickable { if (videoPart) openVideoPart(ctx, part, partCt ?: "video/*") else viewerPart = part },
                            )
                        }
                    }
                    viewerPart?.let { CarrierPictureViewerDialog(it) { viewerPart = null } }
                }
                ProviderPictures(pictures)
                // #747 whitespace-faithful bubbles: render the body verbatim
                // whenever it holds any character (blank stays blank); never
                // drop whitespace-only payloads by a blank check.
                if (item.body.isNotEmpty()) Text(
                    text = item.body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (item.isOutgoing) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                ) else if (pictures.isEmpty() && !item.id.startsWith("mms:")) {
                    // #1114: a text-less SIP arrival (only a picture or file, or
                    // one empty piece of a long text) is a stored row with no
                    // readable text and no picture to render: say so instead
                    // of an empty bubble. Carrier picture rows keep their
                    // picture / unavailable / pending rows above.
                    Text(
                        // #1145 signature 1: an empty piece in the burst of a
                        // cut long text says part of the text was lost; a
                        // standalone text-less arrival keeps the generic text.
                        text = stringResource(
                            if (item.lostPartPlaceholder) R.string.messages_sip_part_lost
                            else R.string.messages_sip_cannot_show,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (item.isOutgoing) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.testTag("message_cannot_show")
                    )
                }
                if (item.id.endsWith(":pending")) {
                    PicturePendingRow(Modifier.testTag("message_picture_retry_hint"))
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = formatMessageTime(item.timestampMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (item.isOutgoing) {
                        when {
                            item.showSendingIndicator -> {
                                Icon(
                                    Icons.Rounded.Schedule,
                                    contentDescription = stringResource(R.string.msg_status_sending),
                                    modifier = Modifier.size(13.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            item.showSentIndicator -> {
                                Icon(
                                    Icons.Rounded.Done,
                                    contentDescription = stringResource(
                                        if (item.status == MessageStatusKind.DELIVERED) {
                                            R.string.msg_status_delivered
                                        } else {
                                            R.string.msg_status_sent
                                        },
                                    ),
                                    modifier = Modifier.size(14.dp),
                                    tint = Color(0xFF34A853)
                                )
                            }
                            item.canRetry -> {
                                Icon(
                                    Icons.Rounded.ErrorOutline,
                                    contentDescription = stringResource(R.string.msg_status_failed),
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                                item.visibleErrorDetail?.let { detail ->
                                    Text(
                                        text = providerDetailText(item, detail),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        // Wraps: the whole reason stays readable. The weight
                                        // keeps room for Retry on the same row.
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                }
                                IconButton(
                                    onClick = onRetry,
                                    enabled = isOnline,
                                    modifier = Modifier.size(20.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Refresh,
                                        contentDescription = stringResource(R.string.retry_button),
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            item.status == MessageStatusKind.UNKNOWN -> {
                                Icon(
                                    Icons.Rounded.ErrorOutline,
                                    contentDescription = stringResource(R.string.msg_status_not_confirmed),
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                // A recorded definitive-failure detail (e.g.
                                // carrier partial failure) stays visible as
                                // error text next to the neutral icon; no
                                // retry is offered for UNKNOWN.
                                item.visibleErrorDetail?.let { detail ->
                                    Text(
                                        text = providerDetailText(item, detail),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
}

/**
 * Long-press action dialog (copy/delete). Copy/delete side effects are emitted
 * to the wiring layer, which owns clipboard/toast/repository callbacks.
 *
 * ES-SMS23 SLICE D: received incoming messages additionally offer the manual
 * 'Report to ScamCallCheck' row (own testTag, separate flow from local block),
 * including Blocked folder messages where showDelete=false. Eligibility reuses
 * the shared PEI23 reporting helper verbatim; no template/eligibility logic is
 * duplicated here. Before opening, a clear affordance dialog states the
 * destination scamcallcheck.com and that the number digits will be part of the
 * URL shown to the site; confirm opens the device browser only (ACTION_VIEW).
 */
@Composable
fun MessageActionDialog(
    item: MessageItemUi,
    onCopy: (MessageItemUi) -> Unit,
    onDelete: (MessageItemUi) -> Unit,
    showDelete: Boolean = true,
    originalPieces: List<MessageItemUi> = emptyList(),
    onDismiss: () -> Unit,
    onReport: ((url: String) -> Unit)? = null
) {
    val context = LocalContext.current
    val reportHome = remember(item) { reportLineCountry(context, item) }
    val reportDigits = remember(item, reportHome) { scamCallCheckReportDigits(item, reportHome) }
    val reportUrl = remember(reportDigits) { reportDigits?.let { ScamCallCheck.reportUrl(it) } }
    var showReportConfirm by remember { mutableStateOf(false) }
    var showPieces by remember(item.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = item.body,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (originalPieces.isNotEmpty() && !showPieces) {
                    TextButton(
                        onClick = { showPieces = true },
                        modifier = Modifier.testTag("message_show_original_parts")
                    ) { Text(stringResource(R.string.counterjoin_show_parts)) }
                }
                if (showPieces) originalPieces.forEach { piece ->
                    Column(Modifier.fillMaxWidth().testTag("message_original_part")) {
                        Text(piece.body, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            formatMessageTime(piece.timestampMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onCopy(item) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.messages_copy),
                            style = MaterialTheme.typography.titleSmall
                        )
                    }
                }

                if (showDelete) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onDelete(item) }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = stringResource(R.string.messages_delete_single),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }

                // ES-SMS23 SLICE D: manual 'Report to ScamCallCheck' for received
                // incoming messages only (isOutgoing=false), INCLUDING Blocked
                // folder messages (this row renders even when showDelete=false).
                // Ineligible senders (outgoing, anonymous/withheld, ambiguous,
                // non-dialable, emergency, hostile digits) hide the row; the URL
                // comes from the shared helper's trusted fixed template only and
                // carries sender digits ONLY - never message text or metadata.
                if (reportUrl != null && onReport != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { showReportConfirm = true }
                            .testTag("messages_action_report_scamcallcheck")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = stringResource(R.string.messages_report_scamcallcheck),
                                style = MaterialTheme.typography.titleSmall
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )

    if (showReportConfirm && reportUrl != null && reportDigits != null && onReport != null) {
        ReportScamCallCheckDialog(
            digits = reportDigits,
            url = reportUrl,
            onOpen = {
                onReport(reportUrl)
                showReportConfirm = false
                onDismiss()
            },
            onDismiss = { showReportConfirm = false }
        )
    }
}

/**
 * ES-SMS23 SLICE D clear affordance before opening the report page: destination
 * scamcallcheck.com + the number digits will be part of the web address (URL)
 * shown to the site. Confirm opens the device browser only - nothing untrusted
 * rendered in-app; the user controls submission on
 * the hosted form (never submitted from the app).
 */
@Composable
private fun ReportScamCallCheckDialog(
    digits: String,
    url: String,
    onOpen: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.messages_report_scamcallcheck)) },
        text = {
            Text(text = stringResource(R.string.messages_report_scamcallcheck_affordance, digits))
        },
        confirmButton = {
            TextButton(
                onClick = onOpen,
                modifier = Modifier.testTag("messages_report_open")
            ) {
                Text(stringResource(R.string.messages_report_scamcallcheck_open))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("messages_report_cancel")
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

/**
 * ES-SMS23 SLICE D eligibility for the manual report row: received incoming
 * messages only (isOutgoing=false), sender number ONLY. Disabled classes reuse
 * the shared PEI23 reporting helper predicates verbatim - anonymous/withheld,
 * ambiguous, non-dialable, emergency senders and hostile digit strings (digits
 * must match ^[0-9]{8,15}$ canonical international digits) never reach the
 * trusted fixed template. Blocked folder incoming messages stay eligible.
 */
/**
 * Verified receiving-line country from the message's accountId (carrier:<subId>
 * retained per message incl Blocked). National senders canonicalize ONLY with
 * this verified line country; ambiguous/missing line => null (fail closed, no
 * report URL). Explicit '+' international stays unambiguous regardless.
 */
internal fun reportLineCountry(context: android.content.Context, item: MessageItemUi): String? {
    val prefix = "carrier:"
    val account = item.accountId ?: return null
    if (!account.startsWith(prefix)) return null
    val sub = account.substring(prefix.length).toIntOrNull() ?: return null
    if (sub < 0 || sub == Int.MAX_VALUE) return null
    // READ_PHONE_STATE is declared in the manifest for other uses; this call
    // site denies politely: without the permission (or on a SecurityException
    // below the guard) the receiving-line country stays UNKNOWN and national
    // senders fail closed (no report URL); explicit '+' international stays
    // usable. No new permission prompt, no blanket suppression. The grant
    // read itself is fail-closed: an unreadable permission answer denies.
    val granted = runCatching {
        context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
    if (!granted) return null
    return runCatching {
        android.telephony.SubscriptionManager.from(context).activeSubscriptionInfoList
            ?.firstOrNull { it.subscriptionId == sub }?.getCountryIso()
            ?.takeIf { it.isNotBlank() }?.uppercase(java.util.Locale.ROOT)
    }.getOrNull()
}

internal fun scamCallCheckReportDigits(item: MessageItemUi, homeCountry: String?): String? {
    if (item.isOutgoing) return null
    val rawSender = item.remoteAddress
    // Raw guard on the untrimmed sender first: leading/trailing controls
    // (tab/newline/NUL) and other non-allowlisted characters must reject
    // before trim or normalization can collapse them into digits.
    if (ScamCallCheck.isNonDialable(rawSender)) return null
    val sender = rawSender.trim()
    if (ScamCallCheck.isAnonymous(sender)) return null
    val digits = ScamCallCheck.canonicalInternationalDigits(rawSender, homeCountry) ?: return null
    if (ScamCallCheck.isAmbiguous(sender, homeCountry)) return null
    val rawDigits = sender.filter { it in '0'..'9' }
    if (ScamCallCheck.isEmergencyDigits(rawDigits, homeCountry) ||
        ScamCallCheck.isEmergencyDigits(digits, homeCountry)
    ) {
        return null
    }
    return digits
}
