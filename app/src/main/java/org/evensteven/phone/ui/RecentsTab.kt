package org.evensteven.phone.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.data.RecentsReadState
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.model.callDirectionLabelRes
import org.evensteven.phone.model.screenedRowText
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import org.evensteven.phone.model.callOutcomeLabelRes
import org.evensteven.phone.model.labelKey
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun RecentsTab(
    logs: List<UnifiedCallRecord>,
    hasVisibleSipLogs: Boolean,
    readState: RecentsReadState = RecentsReadState.LOADED,
    listState: LazyListState,
    previousNewestKey: MutableState<String?>,
    filter: RecentsFilter,
    selectedKeys: Set<String>,
    multiLine: Boolean,
    onFilterChange: (RecentsFilter) -> Unit,
    onToggleSelect: (List<String>) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onDeleteSelected: () -> Unit,
    onOpenCard: (List<UnifiedCallRecord>) -> Unit,
    onClearSip: () -> Unit,
    truncated: Boolean,
    truncatedCap: Int,
    groupedCallsEnabled: Boolean = true,
    // #1464: one entry per SIM line with waiting voicemail; tap calls voicemail on that SIM.
    waitingVoicemail: List<WaitingVoicemailLine> = emptyList(),
    onTapVoicemail: (WaitingVoicemailLine) -> Unit = {},
    /** Set while SIM calls are hidden because the user has not agreed; opens the explanation. */
    onExplainSimCalls: (() -> Unit)? = null,
    /** #1521 permission case: no call-log access (not the phone app) and no rows to show. */
    noCallAccessNote: Int? = null,
    /** #1521: filtered technical reason behind a FAILED read; null = no See more info. */
    readErrorReason: String? = null
) {
    val inSelectionMode = selectedKeys.isNotEmpty()
    val explainSimCalls = onExplainSimCalls?.takeIf { filter != RecentsFilter.SIP }
    val callAccessNote = noCallAccessNote?.takeIf { filter != RecentsFilter.SIP }

    // #1383: repeated calls collapse into one row while the setting is on; the
    // groups are newest-first exactly like the logs they come from.
    val groups = remember(logs, groupedCallsEnabled) {
        groupConsecutiveRecents(logs, groupedCallsEnabled)
    }

    // Hoisted current time for row age computation (#837): ticks once per
    // minute while the tab is shown so relative timestamps update.
    val nowMs = remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            nowMs.value = System.currentTimeMillis()
        }
    }

    // A new call stays visible for a user at the top (#837)
    KeepNewestRowVisible(groups.firstOrNull()?.uniqueKey, listState, previousNewestKey)

    Column(Modifier.fillMaxSize()) {
        if (inSelectionMode) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onClearSelection) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.cancel),
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                    Text(
                        text = pluralStringResource(R.plurals.recents_selected_count, selectedKeys.size, selectedKeys.size),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onSelectAll) {
                        Icon(
                            Icons.Rounded.SelectAll,
                            contentDescription = stringResource(R.string.select_all),
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                    IconButton(onClick = onDeleteSelected) {
                        Icon(
                            Icons.Rounded.Delete,
                            contentDescription = stringResource(R.string.delete),
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        } else {
            BoxWithConstraints {
                val compactChips = maxWidth < 340.dp
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = filter == RecentsFilter.ALL,
                            onClick = { onFilterChange(RecentsFilter.ALL) },
                            label = { Text(stringResource(R.string.filter_all), maxLines = 1) }
                        )
                        FilterChip(
                            selected = filter == RecentsFilter.MISSED,
                            onClick = { onFilterChange(RecentsFilter.MISSED) },
                            label = { Text(stringResource(R.string.recents_result_missed), maxLines = 1) }
                        )
                        FilterChip(
                            selected = filter == RecentsFilter.SIM,
                            onClick = { onFilterChange(RecentsFilter.SIM) },
                            label = { Text(stringResource(R.string.filter_sim), maxLines = 1) }
                        )
                        FilterChip(
                            selected = filter == RecentsFilter.SIP,
                            onClick = { onFilterChange(RecentsFilter.SIP) },
                            label = { Text(stringResource(R.string.filter_sip), maxLines = 1) }
                        )
                        if (compactChips && hasVisibleSipLogs) {
                            TextButton(
                                onClick = onClearSip,
                                contentPadding = PaddingValues(horizontal = 8.dp)
                            ) {
                                Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    stringResource(R.string.clear_sip_logs),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                    if (!compactChips && hasVisibleSipLogs) {
                        Spacer(Modifier.width(4.dp))
                        TextButton(
                            onClick = onClearSip,
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                stringResource(R.string.clear_sip_logs),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }

        // #1464: the waiting-voicemail badges sit between the filter row and
        // the list, one small row per SIM line whose subscription reports
        // waiting voicemail. Hidden while selection mode replaces the row.
        if (!inSelectionMode && waitingVoicemail.isNotEmpty()) {
            waitingVoicemail.forEach { line ->
                RecentsWaitingVoicemailRow(line = line, onTapVoicemail = onTapVoicemail)
            }
        }

        if (logs.isEmpty()) {
            var showReadErrorDetail by rememberSaveable(readErrorReason) { mutableStateOf(false) }
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        when {
                            explainSimCalls != null -> SimCallsHiddenNote(explainSimCalls)
                            readState == RecentsReadState.LOADING -> RecentsStateLoading()
                            readState == RecentsReadState.FAILED -> Text(
                                text = stringResource(R.string.recents_read_error),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            callAccessNote != null -> Text(
                                text = stringResource(callAccessNote),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                            else -> Text(
                                text = stringResource(R.string.recents_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // #1521: the failed read actually displayed above offers
                        // More info. Under another branch — the SIM consent note,
                        // loading, the role note or the empty wording — neither
                        // the See more info button nor More info may appear,
                        // even when a reason was captured.
                        if (readState == RecentsReadState.FAILED && readErrorReason != null &&
                            explainSimCalls == null
                        ) {
                            TextButton(
                                onClick = { showReadErrorDetail = true },
                                modifier = Modifier.testTag("recents_read_error_more")
                            ) {
                                Text(stringResource(R.string.recents_read_error_more))
                            }
                            if (showReadErrorDetail) {
                                Column(
                                    Modifier
                                        .testTag("recents_read_error_detail")
                                        .padding(top = 8.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = stringResource(R.string.call_failure_more_info),
                                        style = MaterialTheme.typography.labelMedium,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                    )
                                    Text(
                                        text = readErrorReason,
                                        style = MaterialTheme.typography.bodySmall,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                    )
                                }
                            }
                        }
                    }
                }
                // #1296: the hint survives a filter that hides every row.
                if (truncated) {
                    RecentsTruncatedFooter(truncatedCap)
                }
            }
        } else {
            // Internet calls are listed, so nothing else would tell that SIM calls are missing.
            explainSimCalls?.let { SimCallsHiddenNote(it, Modifier.fillMaxWidth()) }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(bottom = 88.dp)
            ) {
                items(
                    items = groups,
                    key = { it.uniqueKey },
                    contentType = { "recent" }
                ) { group ->
                    RecentRowItem(
                        rec = group.head,
                        isSelected = group.allKeys.any { it in selectedKeys },
                        inSelectionMode = inSelectionMode,
                        multiLine = multiLine,
                        count = group.count,
                        nowMs = nowMs.value,
                        onToggleSelect = { onToggleSelect(group.allKeys) },
                        onOpenCard = { onOpenCard(group.calls) }
                    )
                }
                // #1296: the list stopped at a history cap, so say that older
                // calls exist instead of letting them vanish without a hint.
                if (truncated) {
                    item {
                        RecentsTruncatedFooter(truncatedCap)
                    }
                }
            }
        }
    }
}

/** #1521 state1: the call history is still being read. No buttons, no More info. */
@Composable
private fun RecentsStateLoading() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxSize()
    ) {
        androidx.compose.material3.CircularProgressIndicator(
            modifier = Modifier.testTag("recents_loading")
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.recents_loading_title),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center
        )
    }
}

/**
 * #1464: one SIM line whose subscription reports waiting voicemail. [label]
 * names the SIM the badge belongs to; tapping routes to that SIM's voicemail.
 */
data class WaitingVoicemailLine(
    val lineId: org.evensteven.phone.model.CallLineId.Sim,
    val label: String,
    val subscriptionId: Int
)

/**
 * #1464: the small waiting-voicemail badge row for one SIM line. Tapping
 * calls voicemail on that SIM; the caller resolves the voicemail number.
 */
@Composable
private fun RecentsWaitingVoicemailRow(
    line: WaitingVoicemailLine,
    onTapVoicemail: (WaitingVoicemailLine) -> Unit
) {
    val context = LocalContext.current
    val label = line.label.ifBlank { context.getString(R.string.history_voicemail) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = context.getString(R.string.recents_waiting_voicemail, label)
            }
            .combinedClickable(
                onClick = { onTapVoicemail(line) }
            )
            .testTag("recents_waiting_voicemail_badge")
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.recents_waiting_voicemail, label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * #1296: the one row Recents adds when a history source hit its cap: older
 * calls are still saved but not shown, and the cap is interpolated with the
 * locale's own thousands grouping (precedent: spam_list_ranges).
 */
@Composable
private fun RecentsTruncatedFooter(cap: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Text(
            text = stringResource(
                R.string.recents_truncated_footer,
                NumberFormat.getIntegerInstance().format(cap)
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentRowItem(
    rec: UnifiedCallRecord,
    isSelected: Boolean,
    inSelectionMode: Boolean,
    multiLine: Boolean,
    count: Int = 1,
    compact: Boolean = false,
    nowMs: Long,
    onToggleSelect: () -> Unit,
    onOpenCard: () -> Unit
) {
    val view = LocalView.current
    // #1293: the personal label draws in the subtitle row below (it was
    // computed into the old subtitle text, which #846 stopped drawing; the
    // label dialog now lives on the call card, not the row).
    val personalLabel = recentPersonalLabel(rec)
    // #833: reason segments per layout -- main reason line exactly as reported
    // plus a small code line under it, derived verbatim-first from the captured
    // failure cause chain; our own words when that reason is missing, vague or
    // declined (CallFailureDisplay.lines). Default null keeps non-failed rows unchanged.
    val failureWords = callFailureWords(LocalContext.current)
    val failureLines = rec.failureFields?.let { CallFailureDisplay.lines(it, rec.transportType, failureWords) }
    val reasonMain = failureLines?.main
    val reasonCode = failureLines?.small
    val rowTitle = rec.remoteName.ifBlank { rec.remoteNumber }
        .ifBlank { stringResource(R.string.history_unknown) }
    val countSuffix = recentTimeCountSuffix(count)
    val rowTitleText = rowTitle + countSuffix
    val numberBeneath = recentNumberBeneathName(rec)
    val bucket = recentsTimeBucket(rec.timestampMs, nowMs)
    val timeWord = when (bucket) {
        RecentsTimeBucket.JUST_NOW -> stringResource(R.string.recents_time_just_now)
        RecentsTimeBucket.MINUTES -> stringResource(R.string.recents_time_minutes, recentsTimeValue(rec.timestampMs, nowMs))
        RecentsTimeBucket.HOURS -> stringResource(R.string.recents_time_hours, recentsTimeValue(rec.timestampMs, nowMs))
        RecentsTimeBucket.DAYS -> stringResource(R.string.recents_time_days, recentsTimeValue(rec.timestampMs, nowMs))
        RecentsTimeBucket.WEEKS -> stringResource(R.string.recents_time_weeks, recentsTimeValue(rec.timestampMs, nowMs))
        RecentsTimeBucket.OLDER -> SimpleDateFormat("dd MMM", Locale.getDefault()).format(Date(rec.timestampMs))
    }
    val directionWord = stringResource(callDirectionLabelRes(rec.direction.labelKey))
    val resultWordRes = callOutcomeLabelRes(rec.outcome.labelKey)
    val blockReason = LocalContext.current.screenedRowText(rec)
    val resultWord = blockReason ?: resultWordRes?.let { stringResource(it) }
    // #1489: the far end's own name, only ever with its label.
    val sentNameLine = recentSentName(rec)?.let { stringResource(R.string.peer_caller_id_name, it) }
    val talkBackTitle = listOfNotNull(rowTitle, numberBeneath, sentNameLine).joinToString(", ")
    val talkBackTime = timeWord + countSuffix
    val talkBackDescription = remember(talkBackTitle, directionWord, resultWord, timeWord, count, personalLabel) {
        recentRowContentDescription(talkBackTitle, directionWord, resultWord, talkBackTime, personalLabel)
    }
    val lineIndicator = multiLine && rec.lineLabel.isNotBlank()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (isSelected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                else Color.Transparent
            )
            .semantics(mergeDescendants = true) {
                contentDescription = talkBackDescription
            }
            .combinedClickable(
                onClick = {
                    if (inSelectionMode) onToggleSelect() else onOpenCard()
                },
                onLongClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onToggleSelect()
                }
            )
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {
            CallHistoryIndicator(rec.direction, Modifier.size(14.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                val isNumericTitle = rec.remoteName.isBlank() || rec.remoteName == rec.remoteNumber
                Text(
                    text = rowTitleText,
                    style = MaterialTheme.typography.titleMedium.copy(
                        textDirection = if (isNumericTitle) TextDirection.Ltr else TextDirection.Content
                    ),
                    fontWeight = FontWeight.Medium,
                    color = if (recentCallIsMissed(rec) || rec.direction == CallDirection.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = if (compact) 2 else 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                // #1383: the number sits under a saved name, above the time row.
                if (numberBeneath != null) {
                    Text(
                        text = numberBeneath,
                        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                }
                if (sentNameLine != null) {
                    Text(
                        text = sentNameLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // #833 b-fix3 defect 4: Recents FAILED row shows the verbatim
                    // reason (main line exactly as reported) plus the small code
                    // line, same layout as the dialog; stays until the user acts
                    // (rows persist; no auto-dismiss). Non-failed rows keep null.
                    if (reasonMain != null) {
                        Text(
                            text = reasonMain,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    if (reasonCode != null) {
                        Text(
                            text = reasonCode,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        text = if (blockReason == null) timeWord else "$timeWord · $blockReason",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (lineIndicator) {
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = rec.lineLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    // #1293: personal label last in the subtitle row so a long
                    // label ellipsizes against the margin, never starving the
                    // time word or the line badge measured before it.
                    if (personalLabel != null) {
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = personalLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/** SIM calls are hidden until the user agrees to the use of the call history. */
@Composable
private fun SimCallsHiddenNote(onExplain: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(R.string.recents_sim_hidden),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        TextButton(onClick = onExplain, modifier = Modifier.testTag("recents_sim_hidden_action")) {
            Text(stringResource(R.string.recents_sim_hidden_action))
        }
    }
}
