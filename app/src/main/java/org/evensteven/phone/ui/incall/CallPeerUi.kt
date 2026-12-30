package org.evensteven.phone.ui.incall

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.PeerIdentity
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.peer
import org.evensteven.phone.telecom.ContactNames
import org.evensteven.phone.telecom.PersonalLabels
import org.evensteven.phone.telecom.withPersonalLabel

/** Saved name of a SIP leg, looked up off the main thread and again when contacts change (#1489). */
@Composable
private fun contactNameOf(transport: CallTransportType, number: String): String? {
    if (transport != CallTransportType.SIP) return null
    val context = LocalContext.current
    val changes by ContactNames.changes.collectAsState()
    val found by produceState(number to ContactNames.cached(number, context), number, changes) {
        value = number to withContext(Dispatchers.IO) { ContactNames.nameFor(context, number) }
    }
    return found.second.takeIf { found.first == number }
}

@Composable
internal fun rememberPeer(call: UnifiedCallInfo): PeerIdentity =
    call.peer(contactNameOf(call.transportType, call.remoteNumber))
        .withPersonalLabel(call.remoteNumber, call.nameSource, PersonalLabels.all.collectAsState().value)

@Composable
internal fun rememberPeer(leg: SecondaryCallInfo): PeerIdentity =
    leg.peer(contactNameOf(leg.transportType, leg.remoteNumber))
        .withPersonalLabel(leg.remoteNumber, leg.nameSource, PersonalLabels.all.collectAsState().value)

@Composable
internal fun PeerIdentity.titleOrUnknown(): String = title ?: stringResource(R.string.history_unknown)

/** The labelled name the far end sent, only when it differs from what is shown. */
@Composable
internal fun SentNameLine(peer: PeerIdentity, color: Color = Color.Unspecified) {
    val name = peer.sentName ?: return
    Text(
        text = stringResource(R.string.peer_caller_id_name, name),
        style = MaterialTheme.typography.bodySmall,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

/**
 * The user's own label for this number (#37), named as such so nobody takes it
 * for a name the caller sent. A label belongs to a number, so when a contact
 * name is the title the number is drawn above the label; [numberDrawn] says
 * that the screen already draws it itself.
 */
@Composable
internal fun PersonalLabelLine(peer: PeerIdentity, color: Color = Color.Unspecified, numberDrawn: Boolean = false) {
    val label = peer.personalLabel ?: return
    val number = peer.number
    if (number != null && !numberDrawn) {
        Text(
            text = number,
            style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("call_labelled_number")
        )
    }
    Text(
        text = stringResource(R.string.label_value_format, stringResource(R.string.caller_label_hint), label),
        style = MaterialTheme.typography.bodySmall,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag("call_personal_label")
    )
}

/** Conference rows are named like every other screen: saved name, else number. */
@Composable
internal fun peerConferenceControls(
    call: UnifiedCallInfo,
    secondary: SecondaryCallInfo?,
): List<ConferenceParticipantControl> = conferenceParticipantControls(
    call.copy(remoteName = rememberPeer(call).title.orEmpty()),
    secondary?.let { it.copy(remoteName = rememberPeer(it).title.orEmpty()) },
)
