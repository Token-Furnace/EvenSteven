package org.evensteven.phone.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.evensteven.phone.R
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord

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
    onOpenDetails: (UnifiedCallRecord) -> Unit,
    onAddFavorite: (UnifiedCallRecord) -> Unit,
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
                        text = stringResource(R.string.recents_selected_count, selectedKeys.size),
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
                }
                if (hasVisibleSipLogs) {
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
                        onOpenDetails = onOpenDetails,
                        onAddFavorite = onAddFavorite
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
    onOpenDetails: (UnifiedCallRecord) -> Unit,
    onAddFavorite: (UnifiedCallRecord) -> Unit
) {
    val view = LocalView.current
    val subtitleText = remember(rec.lineLabel, rec.timestampMs, rec.durationSec) {
        val timeStr = dateFormat.format(Date(rec.timestampMs))
        val dur = if (rec.durationSec > 0) " • ${rec.durationSec}s" else ""
        "${rec.lineLabel} • $timeStr$dur"
    }

    Row(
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
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(44.dp)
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
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            val isNumericTitle = rec.remoteName.isBlank() || rec.remoteName == rec.remoteNumber
            Text(
                text = rec.remoteName.ifBlank { rec.remoteNumber },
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
            Row(verticalAlignment = Alignment.CenterVertically) {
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
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (!inSelectionMode) {
            IconButton(onClick = { onOpenDetails(rec) }) {
                Icon(
                    Icons.Rounded.Info,
                    contentDescription = stringResource(R.string.contact_action_add),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = { onAddFavorite(rec) }) {
                Icon(
                    Icons.Rounded.StarBorder,
                    contentDescription = stringResource(R.string.add_to_favorites),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = { onCall(rec) }) {
                Icon(
                    Icons.Rounded.Call,
                    contentDescription = stringResource(R.string.call),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
