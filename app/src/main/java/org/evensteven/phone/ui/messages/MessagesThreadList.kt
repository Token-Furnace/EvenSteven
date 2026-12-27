package org.evensteven.phone.ui.messages

import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.ui.KeepNewestRowVisible

/** Empty state shown when there are no conversations. Rendering only: no model/SDK types. */
@Composable
fun MessagesEmptyState(hasEnabledSip: Boolean, onComposeNew: () -> Unit, hasSim: Boolean = false) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Rounded.ChatBubbleOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(48.dp)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(
                    if (hasSim) R.string.messages_empty_carrier_title else R.string.messages_empty_title
                ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center
            )
            if (!hasSim) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(
                        if (hasEnabledSip) R.string.messages_empty_subtitle else R.string.messages_no_sip_hint
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
            if (hasEnabledSip) {
                Spacer(Modifier.height(16.dp))
                Button(onClick = onComposeNew) {
                    Text(stringResource(R.string.messages_new))
                }
            }
        }
    }
}

/** #1509: the carrier history read is in flight; never render "empty" meanwhile. */
@Composable
private fun MessagesLoading() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.material3.CircularProgressIndicator(
            modifier = Modifier.testTag("messages_loading")
        )
    }
}

/** #1509: the carrier history read failed; say so instead of an empty list. */
@Composable
private fun MessagesReadError(error: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = error,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center
        )
    }
}

/**
 * Thread list. Order is exactly [items] order — never sorted.
 * [onOpen] receives the item index so the wiring layer can resolve the exact
 * original conversation object even if two thread keys collide.
 */
@Composable
fun ThreadList(
    items: List<ThreadListItemUi>,
    listState: LazyListState,
    previousNewestKey: MutableState<String?>,
    hasEnabledSip: Boolean,
    onOpen: (Int, ThreadListItemUi) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onComposeNew: () -> Unit,
    // #1509: carrier-history read lifecycle. Defaults keep every existing caller.
    loading: Boolean = false,
    readError: String? = null,
    hasSim: Boolean = false
) {
    if (items.isEmpty()) {
        when {
            // #1509: a failed read says so instead of an empty list.
            readError != null -> MessagesReadError(readError)
            // #1509: never render the empty state while the read is in flight.
            loading -> MessagesLoading()
            else -> MessagesEmptyState(hasEnabledSip = hasEnabledSip, onComposeNew = onComposeNew, hasSim = hasSim)
        }
        return
    }
    // Issue #962: deleting a whole conversation is destructive, so the
    // list-row trash tap only selects the row; the shared confirmation
    // dialog runs the existing delete callback on explicit confirm.
    var pendingDelete by remember { mutableStateOf<ThreadListItemUi?>(null) }
    // First occurrence keeps the bare threadKey (original key); duplicates get a
    // stable suffix so duplicate threads stay visible instead of crashing LazyColumn.
    val keys = remember(items) { stableMessageKeys(items.map { it.threadKey }) }
    KeepNewestRowVisible(keys.firstOrNull(), listState, previousNewestKey)
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 92.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize().testTag("messages_thread_list")
    ) {
        if (items.allCaughtUp()) {
            item(key = "all_caught_up") {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth().testTag("messages_all_caught_up")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.messages_all_caught_up),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                }
            }
        }
        itemsIndexed(items, key = { index, _ -> keys[index] }) { index, item ->
            ThreadRow(
                item = item,
                onOpen = { onOpen(index, item) },
                onDelete = { pendingDelete = item }
            )
        }
    }

    pendingDelete?.let { pending ->
        DeleteConversationConfirmDialog(
            conversationTitle = pending.title,
            threadKey = pending.threadKey,
            onConfirm = {
                pendingDelete = null
                onDeleteConversation(pending.threadKey)
            },
            onDismiss = { pendingDelete = null }
        )
    }
}

@Composable
private fun ThreadRow(item: ThreadListItemUi, onOpen: () -> Unit, onDelete: () -> Unit) {
    val statusDot = registrationKindColor(
        item.registrationKind,
        MaterialTheme.colorScheme.error,
        MaterialTheme.colorScheme.outline
    )
    // Read-state colours come from theme container roles (light- and
    // dark-safe pairings), never colour alone: NEW/UNREAD also get bold
    // text, the count badge and a visible New/Unread label below.
    val colors = MaterialTheme.colorScheme
    val isNew = item.readState == ThreadReadState.NEW
    val isUnread = item.readState == ThreadReadState.UNREAD
    val rowColor = when (item.readState) {
        ThreadReadState.NEW -> colors.primaryContainer
        ThreadReadState.UNREAD -> colors.surfaceContainerHigh
        ThreadReadState.READ -> colors.surfaceContainerLow
    }
    val onRow = if (isNew) colors.onPrimaryContainer else colors.onSurface
    val onRowMuted = if (isNew) {
        colors.onPrimaryContainer.copy(alpha = 0.8f)
    } else {
        colors.onSurfaceVariant
    }
    val avatarColor = when (item.readState) {
        ThreadReadState.NEW -> colors.primary
        ThreadReadState.UNREAD -> colors.secondaryContainer
        ThreadReadState.READ -> colors.surfaceVariant
    }
    val avatarTextColor = when (item.readState) {
        ThreadReadState.NEW -> colors.onPrimary
        ThreadReadState.UNREAD -> colors.onSecondaryContainer
        ThreadReadState.READ -> colors.onSurfaceVariant
    }
    val stateLabelRes = when (item.readState) {
        ThreadReadState.NEW -> R.string.messages_state_new
        ThreadReadState.UNREAD -> R.string.messages_state_unread
        ThreadReadState.READ -> null
    }
    val stateLabelColor = if (isNew) colors.onPrimaryContainer else colors.primary
    // Assembled outside Text(): a literal bullet inside Text() trips the
    // locale-parity hardcoded-string rule.
    val stateLabelText = stateLabelRes?.let { "• " + stringResource(it) }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = rowColor,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable { onOpen() }
            .testTag("messages_thread_row")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = avatarColor,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = item.initial,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = avatarTextColor
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (item.hasUnread || isNew || isUnread) {
                            FontWeight.Bold
                        } else {
                            FontWeight.SemiBold
                        },
                        color = onRow,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = formatMessageTime(item.timestampMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = onRowMuted
                    )
                }

                Spacer(Modifier.height(2.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = item.preview.ifBlank {
                            stringResource(
                                if (item.previewIsCannotShow) R.string.messages_sip_cannot_show
                                else R.string.messages_mms_picture_message
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (isNew) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (item.hasUnread || isNew || isUnread) {
                            onRow
                        } else {
                            onRowMuted
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (item.hasUnread) {
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary
                        ) {
                            Text(
                                text = item.unreadCount.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(statusDot)
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = item.accountLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = onRowMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    // Visible state label: screen readers announce the same
                    // word, so the state is never carried by colour alone.
                    if (stateLabelText != null) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stateLabelText,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = stateLabelColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Blocked folder rows are provider-owned close-only (no delete
            // path in the blocked store); don't offer a trash affordance.
            if (item.threadKey != org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY) {
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(34.dp).testTag("messages_thread_delete_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = stringResource(R.string.delete),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            }
        }
    }
}
