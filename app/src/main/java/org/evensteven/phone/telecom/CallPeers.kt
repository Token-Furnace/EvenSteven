package org.evensteven.phone.telecom

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.data.personalLabelFor
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.PeerIdentity
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.peer

/** "Caller ID name: ..." for a sent name that differs from the title, else null (#1489). */
internal fun Context.callerIdLine(peer: PeerIdentity): String? =
    peer.sentName?.let { getString(R.string.peer_caller_id_name, it) }

/** What a call notice says about the caller besides title and number: the sent name, then the user's own label (#37). */
internal fun Context.callerDetails(peer: PeerIdentity): String? = listOfNotNull(
    callerIdLine(peer),
    peer.personalLabel?.let { getString(R.string.label_value_format, getString(R.string.caller_label_hint), it) },
).joinToString(getString(R.string.display_separator_bullet)).ifEmpty { null }

/**
 * Who is on a call, for notices and Telecom (#1489): never waits for the
 * contacts provider. A SIM leg already carries its contact from
 * [CellularCallManager]; a SIP leg uses [ContactNames].
 */
internal object CallPeers {
    private const val NOTICE_LISTED_MS = 500L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notices = ConcurrentHashMap<String, Job>()

    fun cached(call: UnifiedCallInfo, context: Context): PeerIdentity =
        call.peer(if (call.transportType == CallTransportType.SIP) ContactNames.cached(call.remoteNumber, context) else null)
            .withPersonalLabel(call.remoteNumber, call.nameSource, PersonalLabels.all.value)

    /** The only name Telecom gets: the saved one, else the number. */
    fun telecomName(number: String, context: Context): String =
        ContactNames.cached(number, context) ?: number

    /**
     * Looks up the names of the SIP legs off the main thread, again after every
     * contacts change, and calls [onNames] on [onScope] when one differs or
     * the user's label for a leg does.
     */
    fun follow(
        context: Context,
        onScope: CoroutineScope,
        active: Flow<UnifiedCallInfo?>,
        secondary: Flow<UnifiedCallInfo?>,
        onNames: () -> Unit,
    ): Job = onScope.launch {
        var numbers: Pair<String?, String?> = null to null
        var shown: Pair<String?, String?> = null to null
        var shownLabels: List<String?> = listOf(null, null)
        combine(
            active.map { it?.takeIf { leg -> leg.transportType == CallTransportType.SIP }?.remoteNumber },
            secondary.map { it?.takeIf { leg -> leg.transportType == CallTransportType.SIP }?.remoteNumber },
            ContactNames.changes,
            PersonalLabels.all,
        ) { first, second, version, labels ->
            Triple(first to second, version, listOf(first, second).map { it?.let { number -> personalLabelFor(number, labels) } })
        }
            .distinctUntilChanged()
            .collectLatest { (legs, _, labels) ->
                val (first, second) = legs
                if (numbers != first to second) {
                    numbers = first to second
                    shown = null to null
                    shownLabels = listOf(null, null)
                }
                if (first == null && second == null) return@collectLatest
                // A label needs no lookup, so it does not wait for the contacts provider.
                if (labels != shownLabels) {
                    shownLabels = labels
                    onNames()
                }
                val names = withContext(Dispatchers.IO) {
                    first?.let { ContactNames.nameFor(context, it) } to
                        second?.let { ContactNames.nameFor(context, it) }
                }
                if (names != shown) {
                    shown = names
                    onNames()
                }
            }
    }

    /**
     * Posts a notice at once with the name known now, then again (as an update)
     * when the lookup or a later contacts change gives another name, for as long
     * as [stillShown] says the user has not dismissed it.
     */
    fun postFollowing(
        context: Context,
        key: String,
        number: String,
        stillShown: () -> Boolean,
        post: (contactName: String?, update: Boolean) -> Unit,
    ) {
        val first = ContactNames.cached(number, context)
        val postedAt = ContactNames.changes.value
        notices.remove(key)?.cancel()
        post(first, false)
        notices[key] = scope.launch {
            var shown = first
            ContactNames.changes.collect { version ->
                val name = ContactNames.nameFor(context, number)
                if (name == shown) return@collect
                // The system may list a notice only a moment after it was posted.
                if (version == postedAt) delay(NOTICE_LISTED_MS)
                if (!stillShown()) return@collect cancel()
                shown = name
                post(name, true)
            }
        }
    }
}
