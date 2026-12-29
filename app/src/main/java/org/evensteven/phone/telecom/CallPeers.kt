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
import org.evensteven.phone.model.CallPhase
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
     * Calls [onNames] on [onScope] when the saved name or the user's label of a
     * SIP leg changes. Names are looked up off the main thread, again after
     * every contacts change. Labels have their own job (#37): a lookup that
     * hangs in the contacts provider can not be interrupted, and a label must
     * not wait for it.
     */
    fun follow(
        context: Context,
        onScope: CoroutineScope,
        active: Flow<UnifiedCallInfo?>,
        secondary: Flow<UnifiedCallInfo?>,
        onNames: () -> Unit,
    ): Job = follow(onScope, active, secondary, { ContactNames.nameFor(context, it) }, onNames)

    internal fun follow(
        onScope: CoroutineScope,
        active: Flow<UnifiedCallInfo?>,
        secondary: Flow<UnifiedCallInfo?>,
        nameFor: (String) -> String?,
        onNames: () -> Unit,
    ): Job = onScope.launch {
        val first = sipNumber(active)
        val second = sipNumber(secondary)
        launch {
            var numbers: Pair<String?, String?> = null to null
            var shown: Pair<String?, String?> = null to null
            combine(first, second, PersonalLabels.all) { a, b, labels ->
                (a to b) to (a?.let { personalLabelFor(it, labels) } to b?.let { personalLabelFor(it, labels) })
            }.collect { (legs, labels) ->
                if (numbers != legs) {
                    numbers = legs
                    shown = null to null
                }
                if (labels != shown) {
                    shown = labels
                    onNames()
                }
            }
        }
        var numbers: Pair<String?, String?> = null to null
        var shown: Pair<String?, String?> = null to null
        combine(first, second, ContactNames.changes) { a, b, version -> Triple(a, b, version) }
            .distinctUntilChanged()
            .collectLatest { (a, b, _) ->
                if (numbers != a to b) {
                    numbers = a to b
                    shown = null to null
                }
                if (a == null && b == null) return@collectLatest
                val names = withContext(Dispatchers.IO) { a?.let(nameFor) to b?.let(nameFor) }
                if (names != shown) {
                    shown = names
                    onNames()
                }
            }
    }

    /** Null without a SIP leg and once it has ended, so nothing refreshes a call that is over. */
    private fun sipNumber(leg: Flow<UnifiedCallInfo?>): Flow<String?> = leg.map {
        it?.takeIf { call -> call.transportType == CallTransportType.SIP && call.phase != CallPhase.ENDED }?.remoteNumber
    }.distinctUntilChanged()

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
