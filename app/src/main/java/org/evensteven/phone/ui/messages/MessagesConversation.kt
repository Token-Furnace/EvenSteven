package org.evensteven.phone.ui.messages

import android.view.HapticFeedbackConstants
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
fun ThreadConversation(
    title: String,
    headerSubtitle: String,
    registrationKind: RegistrationKind,
    bannerText: String?,
    canCall: Boolean,
    items: List<MessageItemUi>,
    listState: LazyListState,
    isOnline: Boolean,
    onCall: () -> Unit,
    onDeleteThread: () -> Unit,
    canDeleteThread: Boolean = true,
    onLongPressMessage: (MessageItemUi) -> Unit,
    onRetryMessage: (MessageItemUi) -> Unit,
    onTapMessage: (MessageItemUi) -> Unit = {},
    picturesOf: @Composable (MessageItemUi) -> List<ProviderMediaStore.Item> = { emptyList() },
    /** Provider name from the account's provider profile, for provider refusals. */
    providerName: String = "the provider",
    onCopyProviderWords: (String) -> Unit = {}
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

    Spacer(Modifier.height(8.dp))
    HorizontalDivider()

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var infoItem by remember { mutableStateOf<MessageItemUi?>(null) }

    // Messages List
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 200.dp, max = 380.dp)
    ) {
        items(items, key = { it.stableKey }) { msg ->
            MessageBubble(
                item = msg,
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

    infoItem?.let { issue ->
        ModalBottomSheet(
            onDismissRequest = { infoItem = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp)
            ) {
                ProviderRefusalInfoSheet(
                    item = issue,
                    providerName = providerName,
                    onCopyProviderWords = onCopyProviderWords,
                    onDismiss = { infoItem = null }
                )
            }
        }
    }
    if (showDeleteConfirm) {
        DeleteConversationConfirmDialog(
            conversationTitle = title,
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
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.messages_delete_conversation_title)) },
        text = {
            Text(stringResource(R.string.messages_delete_conversation_message, conversationTitle))
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("messages_delete_conversation_confirm_button")
            ) {
                Text(
                    stringResource(R.string.delete),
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    item: MessageItemUi,
    isOnline: Boolean,
    onLongPress: () -> Unit,
    onRetry: () -> Unit,
    onTap: () -> Unit = {},
    pictures: List<ProviderMediaStore.Item> = emptyList(),
    providerName: String = "the provider",
    onCopyProviderWords: (String) -> Unit = {},
    onProviderIssueInfo: () -> Unit = {}
) {
    val view = LocalView.current
    Row(
        modifier = Modifier.fillMaxWidth(),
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
                    if (picture == null && decodeAttempted && !item.id.endsWith(":pending")) {
                        PictureUnavailableRow(Modifier.testTag("message_picture_unavailable"))
                    } else {
                        picture?.let { bmp ->
                            androidx.compose.foundation.Image(
                                bitmap = bmp,
                                contentDescription = stringResource(R.string.messages_mms_picture_description, bmp.width, bmp.height),
                                Modifier
                                    .testTag("message_picture")
                                    .widthIn(max = 240.dp)
                                    .clickable { viewerPart = part },
                            )
                        }
                    }
                    viewerPart?.let { CarrierPictureViewerDialog(it) { viewerPart = null } }
                }
                ProviderPictures(pictures)
                if (item.body.isNotBlank()) Text(
                    text = item.body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (item.isOutgoing) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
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
                                item.visibleErrorDetail?.let { detail ->
                                    // The provider's own words: full width, copyable, never ellipsized.
                                    SelectionContainer {
                                        Text(
                                            text = detail,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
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
                                IconButton(
                                    onClick = onProviderIssueInfo,
                                    modifier = Modifier.testTag("provider_issue_info_rejected")
                                ) {
                                    Icon(
                                        Icons.Rounded.Info,
                                        contentDescription = stringResource(R.string.msg_provider_refusal_info),
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            item.canRetry -> {
                                Icon(
                                    Icons.Rounded.ErrorOutline,
                                    contentDescription = stringResource(R.string.msg_status_failed),
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                                item.visibleErrorDetail?.let { detail ->
                                    SelectionContainer {
                                        Text(
                                            text = detail,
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
                                        text = detail,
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.provider_refusal_attribution, providerName),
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
 * SLICE-B seam placeholder (PROVIDER-REJECT): the reusable provider-issue sheet
 * belongs to slice B. This plain sheet keeps slice C self-contained: the
 * attribution line and the provider's own words, copyable.
 */
@Composable
fun ProviderRefusalInfoSheet(
    item: MessageItemUi,
    providerName: String,
    onCopyProviderWords: (String) -> Unit,
    onDismiss: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.provider_refusal_attribution, providerName),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
        )
        item.errorDetail.takeIf { it.isNotBlank() }?.let { words ->
            SelectionContainer(
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = words,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(
                onClick = { onCopyProviderWords(words) },
                modifier = Modifier.testTag("provider_issue_copy_words")
            ) {
                Icon(
                    Icons.Rounded.ContentCopy,
                    contentDescription = stringResource(R.string.messages_copy),
                    modifier = Modifier.size(14.dp)
                )
            }
        }
        TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.close))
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
    onDismiss: () -> Unit
) {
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
