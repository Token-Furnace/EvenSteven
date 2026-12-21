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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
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
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.sip.VideoButtonEligibility
import org.evensteven.phone.sip.VideoButtonState
import org.evensteven.phone.sip.videoButtonEligibility
import org.evensteven.phone.ui.contacts.ContactCardSheet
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
    filter: RecentsFilter,
    selectedKeys: Set<String>,
    onFilterChange: (RecentsFilter) -> Unit,
    onToggleSelect: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onDeleteSelected: () -> Unit,
    onCall: (UnifiedCallRecord) -> Unit,
    // Issue #750 Part B slice 5: live lines for per-record video eligibility
    // + video-call action. Defaults keep preview/test callers compiling and
    // hide every video button (empty snapshot -> HIDDEN).
    lines: AvailableLinesSnapshot = AvailableLinesSnapshot(emptyList(), emptyList()),
    onCallVideo: (UnifiedCallRecord) -> Unit = {},
    onOpenDetails: (UnifiedCallRecord) -> Unit,
    onAddFavorite: (UnifiedCallRecord) -> Unit,
    onSetLabel: (UnifiedCallRecord, String) -> Unit,
    onClearLabel: (UnifiedCallRecord) -> Unit,
    onClearSip: () -> Unit
) {
    val dateFormat = remember { SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()) }
    val inSelectionMode = selectedKeys.isNotEmpty()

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
            // Compact chips row (#8 slice 7): at <340dp the sibling Clear-SIP
            // button ate its intrinsic width first and half-clipped the SIM
            // chip at the viewport edge; at compact it instead trails inside
            // the scrollable chips Row, so the chips viewport is full width.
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
                        dateFormat = dateFormat,
                        isSelected = rec.uniqueKey in selectedKeys,
                        inSelectionMode = inSelectionMode,
                        onToggleSelect = { onToggleSelect(rec.uniqueKey) },
                        onCall = onCall,
                        lines = lines,
                        onCallVideo = onCallVideo,
                        onOpenDetails = onOpenDetails,
                        onAddFavorite = onAddFavorite,
                        onSetLabel = onSetLabel,
                        onClearLabel = onClearLabel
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
    dateFormat: SimpleDateFormat,
    isSelected: Boolean,
    inSelectionMode: Boolean,
    onToggleSelect: () -> Unit,
    onCall: (UnifiedCallRecord) -> Unit,
    // Issue #750 Part B slice 5: per-record video eligibility + action.
    lines: AvailableLinesSnapshot = AvailableLinesSnapshot(emptyList(), emptyList()),
    onCallVideo: (UnifiedCallRecord) -> Unit = {},
    onOpenDetails: (UnifiedCallRecord) -> Unit,
    onAddFavorite: (UnifiedCallRecord) -> Unit,
    onSetLabel: (UnifiedCallRecord, String) -> Unit,
    onClearLabel: (UnifiedCallRecord) -> Unit
) {
    val view = LocalView.current
    var showLabelDialog by remember(rec.uniqueKey) { mutableStateOf(false) }
    val labelEligible = personalLabelEligible(rec)
    val personalLabel = recentPersonalLabel(rec)
    val sourceLabel = recentNameSourceLabel(rec.nameSource)
    val sourceWord = sourceLabel?.let { stringResource(it.labelRes) }
    val numberAppend = remember(rec) { recentNumberToAppend(rec) }
    val separator = stringResource(R.string.display_separator_bullet)
    val durationText = if (rec.durationSec > 0) {
        stringResource(R.string.duration_seconds_short, rec.durationSec)
    } else {
        null
    }
    val subtitleText = remember(rec.lineLabel, rec.timestampMs, rec.durationSec, sourceWord, numberAppend, personalLabel, separator, durationText) {
        buildRecentSubtitle(
            lineLabel = rec.lineLabel,
            timeText = dateFormat.format(Date(rec.timestampMs)),
            durationSec = rec.durationSec,
            sourceLabelWord = sourceWord,
            numberAppend = numberAppend,
            personalLabelWord = personalLabel,
            separator = separator,
            durationText = durationText
        )
    }
    val rowTitle = rec.remoteName.ifBlank { rec.remoteNumber }
    val talkBackDescription = remember(rowTitle, subtitleText, sourceWord) {
        recentRowContentDescription(rowTitle, subtitleText, sourceWord)
    }

    // Compact density at narrow widths (#8): at ~274dp available the fixed
    // siblings (44dp avatar + 14dp spacer + up to four 48dp actions + 40dp
    // padding) left the weighted text column ~0dp and title/subtitle vanished
    // from the hierarchy. Every change below is gated on [compact]; at
    // >=340dp sizes, order and visuals are unchanged (the outer Column is
    // the combinedClickable host in both modes; Row2 exists only at compact).
    // Slice 9: fontScale >= 1.2f also triggers compact — at 360dp/1.3 the
    // single-row column still starved (~70dp); 1.15-1.19 residual accepted.
    BoxWithConstraints {
        val compact = maxWidth < 340.dp || LocalDensity.current.fontScale >= 1.2f
        // Trailing actions, shared by both layouts below (#8 slice 7): at
        // compact they move to a second row so Row1's text column keeps the
        // full width; order (Edit, Info, Star, Call) and star-omission at
        // compact are identical in both modes.
        val rowActions: @Composable () -> Unit = {
            // Personal-label affordance (#37): only for an eligible visible
            // number (blank-number rows never offer it).
            if (labelEligible) {
                IconButton(onClick = { showLabelDialog = true }) {
                    Icon(
                        Icons.Rounded.Edit,
                        contentDescription = stringResource(
                            if (personalLabel != null) {
                                R.string.caller_label_edit_title
                            } else {
                                R.string.caller_label_add_title
                            }
                        ),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            IconButton(onClick = { onOpenDetails(rec) }) {
                Icon(
                    Icons.Rounded.Info,
                    contentDescription = stringResource(R.string.contact_action_add),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // At compact width the star yields to title/subtitle: add-favorite
            // stays reachable via Info -> ContactCardSheet Favorite action,
            // while the Edit-label affordance exists only on this row (#8).
            if (!compact) {
                IconButton(onClick = { onAddFavorite(rec) }) {
                    Icon(
                        Icons.Rounded.StarBorder,
                        contentDescription = stringResource(R.string.add_to_favorites),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            // Issue #750 Part B slice 5: video action for SIP records whose
            // account resolves and allows video (hidden otherwise).
            val recVideoEligibility = recentsVideoEligibility(rec, lines)
            if (recVideoEligibility.state != VideoButtonState.HIDDEN) {
                IconButton(
                    onClick = { onCallVideo(rec) },
                    enabled = recVideoEligibility.state == VideoButtonState.VISIBLE,
                    modifier = Modifier.testTag("recents_sip_video_button")
                ) {
                    Icon(
                        Icons.Rounded.Videocam,
                        contentDescription = stringResource(R.string.video),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
            IconButton(onClick = { onCall(rec) }) {
                Icon(
                    Icons.Rounded.Call,
                    contentDescription = stringResource(R.string.call),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    if (isSelected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                    else Color.Transparent
                )
                .combinedClickable(
                    onClick = {
                        if (inSelectionMode) onToggleSelect() else onCall(rec)
                    },
                    onLongClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        onToggleSelect()
                    }
                )
                .padding(horizontal = if (compact) 12.dp else 20.dp, vertical = 12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(if (compact) 36.dp else 44.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                isSelected -> MaterialTheme.colorScheme.primary
                                rec.transportType == CallTransportType.CELLULAR -> MaterialTheme.colorScheme.primaryContainer
                                else -> MaterialTheme.colorScheme.surfaceContainerHighest
                            }
                        )
                ) {
                    if (isSelected) {
                        Icon(
                            Icons.Rounded.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                    } else {
                        Text(
                            text = rec.initialChar,
                            style = MaterialTheme.typography.titleMedium,
                            color = if (rec.transportType == CallTransportType.CELLULAR) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                    }
                }
                Spacer(Modifier.width(if (compact) 10.dp else 14.dp))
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
                        maxLines = if (compact) 2 else 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.semantics(mergeDescendants = true) {
                            contentDescription = talkBackDescription
                        }
                    ) {
                        CallHistoryIndicator(rec.direction, Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = if (rec.transportType == CallTransportType.CELLULAR) {
                                Icons.Rounded.SimCard
                            } else {
                                Icons.Rounded.AlternateEmail
                            },
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = subtitleText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (compact) 2 else 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (!compact && !inSelectionMode) {
                    rowActions()
                }
            }
            if (compact && !inSelectionMode) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    rowActions()
                }
            }
            }
    }
    if (showLabelDialog && labelEligible) {
        CallerLabelDialog(
            record = rec,
            onSave = { label ->
                onSetLabel(rec, label)
                showLabelDialog = false
            },
            onRemove = {
                onClearLabel(rec)
                showLabelDialog = false
            },
            onDismiss = { showLabelDialog = false }
        )
    }
}

/**
 * Add/edit/remove a personal caller label for one Recents row's visible
 * number (issue #37), following [FavoriteEditorDialog]'s shape. The label is
 * a local annotation only: saving/removing never changes the row's name,
 * source, screening, or blocking behaviour, and nothing is uploaded.
 */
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
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                enabled = label.isNotBlank(),
                onClick = { onSave(label.trim()) }
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (hasLabel) {
                    TextButton(onClick = onRemove) {
                        Text(stringResource(R.string.caller_label_remove))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    )
}
