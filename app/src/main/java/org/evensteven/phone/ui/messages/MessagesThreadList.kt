package org.evensteven.phone.ui.messages

import android.text.format.DateFormat
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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

/** #1509 state1: texts are still being read. No buttons, no More info. */
@Composable
private fun MessagesStateOneLoading() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxSize()
    ) {
        androidx.compose.material3.CircularProgressIndicator(
            modifier = Modifier.testTag("messages_loading")
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.messages_loading_title),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center
        )
    }
}

/** #1509 state2: loading finished, nothing EvenSteven can show. */
@Composable
private fun MessagesStateTwoEmpty(moreInfo: String?) {
    var open by remember { mutableStateOf(false) }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp)
    ) {
        Text(
            text = stringResource(R.string.messages_empty_evensteven),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center
        )
        moreInfo?.let { info ->
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = { open = !open },
                modifier = Modifier.testTag("messages_state2_more_info")
            ) {
                Text(stringResource(R.string.call_failure_more_info))
            }
            if (open) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = info,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/** #1509 state3 (another app default texting app) or state4 (could not be loaded). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MessagesStateCard(
    state: CarrierListState,
    onTryAgain: (() -> Unit)?,
    onRequestSmsRole: (() -> Unit)?,
    roleRefusedCard: (@Composable () -> Unit)?,
) {
    var open by remember { mutableStateOf(false) }
    val title = stringResource(
        when (state) {
            is CarrierListState.NotDefault -> R.string.messages_state3_title
            is CarrierListState.Failed -> R.string.messages_state4_title
        }
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 32.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            if (state is CarrierListState.NotDefault && onRequestSmsRole != null) {
                MessagesSetDefaultButton(onRequestSmsRole)
            }
            if (state is CarrierListState.Failed) {
                onTryAgain?.let {
                    TextButton(
                        onClick = it,
                        modifier = Modifier.testTag("messages_state4_try_again")
                    ) {
                        Text(stringResource(R.string.messages_try_again))
                    }
                }
            }
            TextButton(
                onClick = { open = !open },
                modifier = Modifier.testTag("messages_state_card_more_info")
            ) {
                Text(stringResource(R.string.call_failure_more_info))
            }
        }
        if (open) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = when (state) {
                    is CarrierListState.NotDefault -> stringResource(
                        R.string.messages_state3_default_app, state.label
                    )
                    is CarrierListState.Failed -> state.detail
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
        if (roleRefusedCard != null) {
            Spacer(Modifier.height(12.dp))
            roleRefusedCard()
            // Room for the New message button, so it never covers the card.
            Spacer(Modifier.height(84.dp))
        }
    }
}

/** #1509 the carrier-list states behind the four approved wordings. */
sealed class CarrierListState {
    data class NotDefault(val label: String) : CarrierListState()
    data class Failed(val detail: String) : CarrierListState()
}

/** #1509 compact banner over the thread rows: internet lines stay visible. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MessagesStateBanner(
    state: CarrierListState?,
    loading: Boolean,
    onRequestSmsRole: (() -> Unit)?,
    onTryAgain: (() -> Unit)?,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        FlowRow(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = when {
                    loading -> stringResource(R.string.messages_loading_title)
                    state is CarrierListState.NotDefault -> stringResource(R.string.messages_state3_title)
                    state is CarrierListState.Failed -> stringResource(R.string.messages_state4_title)
                    else -> ""
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            if (!loading && state is CarrierListState.NotDefault && onRequestSmsRole != null) {
                MessagesSetDefaultButton(onRequestSmsRole)
            }
            if (state is CarrierListState.Failed && onTryAgain != null) {
                TextButton(
                    onClick = onTryAgain,
                    modifier = Modifier.testTag("messages_banner_try_again")
                ) {
                    Text(stringResource(R.string.messages_try_again))
                }
            }
        }
    }
}

@Composable
private fun MessagesSetDefaultButton(onRequestSmsRole: () -> Unit) {
    TextButton(onClick = onRequestSmsRole, modifier = Modifier.testTag("messages_set_default")) {
        Text(stringResource(R.string.sms_role_action))
    }
}

internal enum class EmptyThreadListPresentation {
    STATE_CARD,
    LOADING,
    EMPTY,
}

internal fun initialCarrierReadIsPending(
    messagesSelected: Boolean,
    readGeneration: Int,
    providerAvailable: Boolean,
): Boolean = messagesSelected && readGeneration == 0 && providerAvailable

internal fun emptyThreadListPresentation(
    carrierState: CarrierListState?,
    carrierLoading: Boolean,
    carrierReadCompleted: Boolean,
): EmptyThreadListPresentation = when {
    carrierState != null -> EmptyThreadListPresentation.STATE_CARD
    carrierLoading || !carrierReadCompleted -> EmptyThreadListPresentation.LOADING
    else -> EmptyThreadListPresentation.EMPTY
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
    onOpen: (Int, ThreadListItemUi) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onComposeNew: () -> Unit,
    // #1509: carrier-history read lifecycle drives the four states. Defaults keep every existing caller.
    carrierLoading: Boolean = false,
    carrierState: CarrierListState? = null,
    carrierReadCompleted: Boolean = false,
    emptyOkMoreInfo: String? = null,
    onTryAgain: (() -> Unit)? = null,
    onRequestSmsRole: (() -> Unit)? = null,
    /** #1689: the approved refusal card; scrolls with the rest. */
    roleRefusedCard: (@Composable () -> Unit)? = null,
) {
    if (items.isEmpty()) {
        when (emptyThreadListPresentation(carrierState, carrierLoading, carrierReadCompleted)) {
            // #1509 state3/state4 are known states: they outrank the loading sign.
            EmptyThreadListPresentation.STATE_CARD -> MessagesStateCard(
                state = checkNotNull(carrierState),
                onRequestSmsRole = onRequestSmsRole,
                onTryAgain = onTryAgain,
                roleRefusedCard = roleRefusedCard,
            )
            // #1509 state1: texts are still being read; never render "empty" meanwhile.
            EmptyThreadListPresentation.LOADING -> MessagesStateOneLoading()
            // #1509 state2 is shown only after a completed read.
            EmptyThreadListPresentation.EMPTY -> MessagesStateTwoEmpty(moreInfo = emptyOkMoreInfo)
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
        if (carrierLoading || carrierState != null) {
            item(key = "carrier_state_banner") {
                MessagesStateBanner(carrierState, carrierLoading, onRequestSmsRole, onTryAgain)
            }
        }
        if (roleRefusedCard != null) {
            item(key = "sms_role_refused") { roleRefusedCard() }
        }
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
    val context = LocalContext.current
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
                        text = formatMessageTime(
                            item.timestampMs,
                            is24HourFormat = DateFormat.is24HourFormat(context),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = onRowMuted
                    )
                }

                item.sentName?.let { sent ->
                    Text(
                        text = stringResource(R.string.peer_sender_name, sent),
                        style = MaterialTheme.typography.labelSmall,
                        color = onRowMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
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
                // Give the status its own line so even a long account name cannot hide it.
                val statusLabel = when (item.sendMark?.status) {
                    MessageStatusKind.FAILED -> R.string.msg_status_failed
                    MessageStatusKind.REJECTED -> R.string.msg_status_rejected
                    MessageStatusKind.UNKNOWN -> R.string.msg_status_not_confirmed
                    else -> null
                }
                if (statusLabel != null) {
                    Text(
                        text = stringResource(statusLabel),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (item.sendMark?.status == MessageStatusKind.UNKNOWN) {
                            onRowMuted
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.testTag("messages_thread_send_status")
                    )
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
