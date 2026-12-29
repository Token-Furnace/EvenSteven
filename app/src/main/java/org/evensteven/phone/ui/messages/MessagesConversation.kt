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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.messaging.ProviderMediaStore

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
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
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
    /** The line's provider for provider refusals; null: not known. */
    providerName: String? = null,
    onCopyProviderWords: (String) -> Unit = {},
    /** The catalogue, for refusals whose cause is known. */
    providerIssues: List<org.evensteven.phone.ui.components.ProviderIssue> = emptyList(),
    /** This line's own number, for the support message. */
    myNumber: String? = null,
    /** The name the far end sent, when it differs from [title] (#1489). */
    sentName: String? = null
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
            if (sentName != null) {
                Text(
                    text = stringResource(R.string.peer_sender_name, sentName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("messages_thread_sent_name")
                )
            }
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

    Spacer(Modifier.height(8.dp))
    HorizontalDivider()

    var infoItem by remember { mutableStateOf<MessageItemUi?>(null) }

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
                pictures = picturesOf(msg),
                providerName = providerName,
                onCopyProviderWords = { onCopyProviderWords(it) },
                onProviderIssueInfo = { infoItem = msg }
            )
        }
    }

    infoItem?.let { item ->
        messageRefusal(item, providerName, picturesOf(item).isNotEmpty(), myNumber, providerIssues)?.let { refusal ->
            org.evensteven.phone.ui.components.ProviderIssueSheet(
                issue = refusal.issue,
                fill = refusal.fill,
                onDismiss = { infoItem = null }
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
    pictures: List<ProviderMediaStore.Item> = emptyList(),
    providerName: String? = null,
    onCopyProviderWords: (String) -> Unit = {},
    onProviderIssueInfo: () -> Unit = {}
) {
    val view = LocalView.current
    val isLocalRefusal = org.evensteven.phone.messaging.VoipMsDirectPort.isLocalRefusal(item.errorDetail)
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
                            item.isRejected -> {
                                Icon(
                                    Icons.Rounded.ErrorOutline,
                                    contentDescription = stringResource(R.string.msg_status_rejected),
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                                IconButton(
                                    onClick = onRetry,
                                    enabled = isOnline,
                                    modifier = Modifier.size(20.dp).testTag("messages_message_retry_rejected")
                                ) {
                                    Icon(
                                        Icons.Rounded.Refresh,
                                        contentDescription = stringResource(R.string.retry_button),
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                                // A check of our own stopped it: no provider to ask.
                                if (!isLocalRefusal) {
                                    org.evensteven.phone.ui.components.ProviderIssueInfoButton(
                                        onClick = onProviderIssueInfo,
                                        contentDescription = stringResource(R.string.msg_provider_refusal_info),
                                        testTag = "provider_issue_info_rejected"
                                    )
                                }
                            }
                            item.canRetry -> {
                                Icon(
                                    Icons.Rounded.ErrorOutline,
                                    contentDescription = stringResource(
                                        if (item.status == MessageStatusKind.REJECTED) R.string.msg_status_rejected else R.string.msg_status_failed
                                    ),
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                                item.visibleErrorDetail?.let { detail ->
                                    SelectionContainer {
                                        Text(
                                            text = providerDetailText(item, detail),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error,
                                            // Wraps: the whole reason stays readable. The weight
                                            // keeps room for Retry on the same row; copyable.
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = onRetry,
                                    enabled = isOnline,
                                    modifier = Modifier.size(20.dp).testTag("messages_message_retry_button")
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
                    if (item.isRejected) {
                        item.visibleErrorDetail?.let { detail ->
                            // The provider's own words on a row of their own: they wrap, never ellipsized,
                            // and leave room for the copy button.
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SelectionContainer(Modifier.weight(1f, fill = false)) {
                                    Text(
                                        text = detail,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                                // Only for the provider's words, not for a sentence of our own.
                                val isOurSentence = detail == org.evensteven.phone.messaging.VoipMsDirectPort.REFUSED_NO_REASON ||
                                    detail == org.evensteven.phone.messaging.VoipMsDirectPort.REFUSED_AUTH
                                if (!isLocalRefusal && !isOurSentence) {
                                    IconButton(
                                        onClick = { onCopyProviderWords(detail) },
                                        modifier = Modifier.testTag("messages_message_copy_provider_words")
                                    ) {
                                        Icon(
                                            Icons.Rounded.ContentCopy,
                                            contentDescription = stringResource(R.string.contact_action_copy),
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (item.isRejected && !isLocalRefusal) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = providerName?.let { stringResource(R.string.provider_refusal_attribution, it) }
                                    ?: stringResource(R.string.provider_refusal_attribution_unknown),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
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
 */
@Composable
fun MessageActionDialog(
    item: MessageItemUi,
    onCopy: (MessageItemUi) -> Unit,
    onDelete: (MessageItemUi) -> Unit,
    showDelete: Boolean = true,
    originalPieces: List<MessageItemUi> = emptyList(),
    onDismiss: () -> Unit
) {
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
                            .testTag("messages_action_delete")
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
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("messages_action_cancel")) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
