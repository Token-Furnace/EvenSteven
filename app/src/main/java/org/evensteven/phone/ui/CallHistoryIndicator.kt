package org.evensteven.phone.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R
import org.evensteven.phone.model.CallDirection

@Composable
internal fun CallHistoryIndicator(direction: CallDirection, iconModifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    when (direction) {
        CallDirection.INCOMING -> Icon(
            Icons.AutoMirrored.Rounded.CallReceived, stringResource(R.string.phase_incoming),
            iconModifier, tint = colors.primary
        )
        CallDirection.OUTGOING -> Icon(
            Icons.AutoMirrored.Rounded.CallMade, stringResource(R.string.history_outgoing),
            iconModifier, tint = Color(0xFF34A853)
        )
        CallDirection.MISSED -> Icon(
            Icons.AutoMirrored.Rounded.CallMissed, stringResource(R.string.history_missed),
            iconModifier, tint = colors.error
        )
        // #846: declined is an icon like the other scan kinds, not a text label.
        CallDirection.REJECTED -> Icon(
            Icons.Rounded.CallEnd, stringResource(R.string.history_declined),
            iconModifier, tint = Color(0xFFFBBC04)
        )
        // #833 STEVE RULING verbatim-first / layout: FAILED call state shown error-colored
        // with a localized TalkBack label. Wording (history_failed) is PENDING-SHRI-RULING;
        // the icon+contentDescription plumbing is exact. Reuse Android system strings
        // for app-originated states where one exists (none for transport-agnostic FAILED yet).
        CallDirection.FAILED -> Icon(
            Icons.AutoMirrored.Rounded.CallMissed, stringResource(R.string.history_failed),
            iconModifier, tint = colors.error
        )
        CallDirection.BLOCKED -> HistoryLabel(R.string.history_blocked)
        CallDirection.ANSWERED_ELSEWHERE -> HistoryLabel(R.string.history_elsewhere)
        CallDirection.VOICEMAIL -> HistoryLabel(R.string.history_voicemail)
        CallDirection.UNKNOWN -> HistoryLabel(R.string.history_unknown)
    }
}

@Composable
private fun HistoryLabel(@androidx.annotation.StringRes label: Int) {
    Text(stringResource(label), style = MaterialTheme.typography.bodySmall)
}
