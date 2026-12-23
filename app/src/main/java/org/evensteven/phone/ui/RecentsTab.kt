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
import androidx.compose.material.icons.rounded.Videocam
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.callDirectionLabelRes
import org.evensteven.phone.model.callOutcomeLabelRes
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.sip.VideoButtonEligibility
import org.evensteven.phone.sip.VideoButtonReason
import org.evensteven.phone.sip.VideoButtonState
import org.evensteven.phone.sip.videoButtonEligibility
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Issue #750 Part B slice 5: video-button eligibility for one call-log
 * record. Only SIP records whose account still resolves get a button;
 * SIM records and records whose account is gone never show one.
 */
internal fun recentsVideoEligibility(
    record: UnifiedCallRecord,
    lines: AvailableLinesSnapshot
): VideoButtonEligibility {
    val sipId = record.lineId as? CallLineId.Sip
        ?: return VideoButtonEligibility(state = VideoButtonState.HIDDEN)
    val descriptor = lines.findSip(sipId)
        ?: return VideoButtonEligibility(state = VideoButtonState.HIDDEN)
    return videoButtonEligibility(
        hasVideoEnabledAccount = lines.sips.any { it.enabled && it.videoEnabled },
        selectedAccountOnline = descriptor.registrationState == RegistrationState.REGISTERED,
        selectedAccountVideoCapable = descriptor.videoEnabled,
    )
}

@Composable
internal fun RecentsTab(
    logs: List<UnifiedCallRecord>,
    hasVisibleSipLogs: Boolean,
    listState: LazyListState,
    previousNewestKey: MutableState<String?>,
    filter: RecentsFilter,
    selectedKeys: Set<String>,
    multiLine: Boolean,
    onFilterChange: (RecentsFilter) -> Unit,
    onToggleSelect: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onDeleteSelected: () -> Unit,
    onOpenCard: (UnifiedCallRecord) -> Unit,
    onClearSip: () -> Unit,
    // Issue #750 Part B slice 5: per-record video redial surfaces.
    lines: AvailableLinesSnapshot = AvailableLinesSnapshot(emptyList(), emptyList()),
    onCallVideoRecord: (UnifiedCallRecord) -> Unit = {}
) {
    val inSelectionMode = selectedKeys.isNotEmpty()

    // Hoisted current time for row age computation (#837): ticks once per
    // minute while the tab is shown so relative timestamps update.
    val nowMs = remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            nowMs.value = System.currentTimeMillis()
        }
    }

    // Track previous newest key to detect when a new call is prepended (#837).
    // Only scroll to top if the user is already at the very top (index 0, offset 0).
    // The caller must keep previousNewestKey as long as listState: this tab leaves
    // composition on a tab switch, while listState still anchors the old first row.
    // A key remembered here would be lost, and a call that arrived on another tab
    // would stay hidden above the visible part.
    val newestKey = logs.firstOrNull()?.uniqueKey

    // Captured during COMPOSITION (before LazyColumn re-layouts) so the list state
    // reflects the pre-insert position. If the user is at top (index==0, offset==0)
    // and a new call is prepended, we scroll. This fixes #837: keyed retention shifts
    // firstVisibleItemIndex to 1 after layout, causing the old check to read false.
    val shouldScrollDecision = remember(newestKey) {
        recentsShouldScrollToTop(
            previousNewestKey = previousNewestKey.value,
            newestKey = newestKey,
            firstVisibleItemIndex = listState.firstVisibleItemIndex,
            firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset
        )
    }

    LaunchedEffect(newestKey) {
        if (newestKey != null && newestKey != previousNewestKey.value) {
            previousNewestKey.value = newestKey
            if (shouldScrollDecision) {
                listState.animateScrollToItem(0)
            }
        }
    }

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

        if (logs.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.recents_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(bottom = 88.dp)
            ) {
                items(
                    items = logs,
                    key = { it.uniqueKey },
                    contentType = { "recent" }
                ) { rec ->
                    RecentRowItem(
                        rec = rec,
                        isSelected = rec.uniqueKey in selectedKeys,
                        inSelectionMode = inSelectionMode,
                        multiLine = multiLine,
                        nowMs = nowMs.value,
                        onToggleSelect = { onToggleSelect(rec.uniqueKey) },
                        onOpenCard = { onOpenCard(rec) },
                        lines = lines,
                        onCallVideoRecord = onCallVideoRecord
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentRowItem(
    rec: UnifiedCallRecord,
    isSelected: Boolean,
    inSelectionMode: Boolean,
    multiLine: Boolean,
    nowMs: Long,
    onToggleSelect: () -> Unit,
    onOpenCard: () -> Unit,
    lines: AvailableLinesSnapshot = AvailableLinesSnapshot(emptyList(), emptyList()),
    onCallVideoRecord: (UnifiedCallRecord) -> Unit = {}
) {
    val view = LocalView.current
    val rowTitle = rec.remoteName.ifBlank { rec.remoteNumber }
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
    val resultWord = resultWordRes?.let { stringResource(it) }
    val talkBackDescription = remember(rowTitle, directionWord, resultWord, timeWord) {
        recentRowContentDescription(rowTitle, directionWord, resultWord, timeWord)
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
                    text = rowTitle,
                    style = MaterialTheme.typography.titleMedium.copy(
                        textDirection = if (isNumericTitle) TextDirection.Ltr else TextDirection.Content
                    ),
                    fontWeight = FontWeight.Medium,
                    color = if (rec.direction == CallDirection.MISSED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = timeWord,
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
                }
            }
                // Issue #750 Part B slice 5: per-record video redial for SIP
                // records whose account resolves and allows video.
                val recVideoEligibility = recentsVideoEligibility(rec, lines)
                if (recVideoEligibility.state != VideoButtonState.HIDDEN) {
                    val videoLabel = videoButtonLabel(rec.remoteName.ifBlank { rec.remoteNumber } + ", " + rec.lineLabel, recVideoEligibility)
                    IconButton(
                        onClick = { onCallVideoRecord(rec) },
                        enabled = recVideoEligibility.state == VideoButtonState.VISIBLE,
                        modifier = Modifier.testTag("recents_sip_video_button")
                    ) {
                        Icon(
                            Icons.Rounded.Videocam,
                            contentDescription = videoLabel,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
        }
    }
}

/** Screen-reader name of a video button: who or which line, and why it is grey. */
@Composable
internal fun videoButtonLabel(target: String, eligibility: VideoButtonEligibility): String {
    val name = stringResource(R.string.video) + ": " + target
    val reason = when (eligibility.reason) {
        VideoButtonReason.NOT_VIDEO_LINE -> stringResource(R.string.sip_video_not_supported_line)
        VideoButtonReason.OFFLINE -> stringResource(R.string.dialpad_line_offline, target)
        null -> return name
    }
    return "$name. $reason"
}
