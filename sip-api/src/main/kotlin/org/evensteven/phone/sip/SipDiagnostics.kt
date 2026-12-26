package org.evensteven.phone.sip

import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount

/**
 * Issue #755 (BASICS Defect C app-side), REDIRECT: the cause is OPEN between
 * ten hypotheses (red-team review section 7.4), so this is INSTRUMENTATION
 * ONLY. It records the facts one B5-style run needs to discriminate them, in
 * one engine-neutral shape above the port. It changes no keepalive setting,
 * no registration behaviour and no UI copy.
 *
 * Every record maps to the hypotheses it can discriminate; the mapping table
 * lives in the PR findings.
 */
enum class SipDiagMarker {
    /** Last user interaction with the app. */
    USER_INTERACTION,

    /** Last screen-off transition. */
    SCREEN_OFF,

    /** Last time the app left the foreground (activity stopped). */
    BACKGROUND,

    /** Last network/route transition seen by the app. */
    NETWORK_TRANSITION,

    /** Last registration callback (any state). */
    REGISTRATION,

    /** Last registration accepted (2xx): proof of a usable signaling path. */
    SIGNALING_SUCCESS,

    /** Last accepted REGISTER that implies an open transport. */
    TRANSPORT_ESTABLISHED,
}

/**
 * Ages of the markers above. This is the section 7.6 answer to "what is
 * actually idle": a 45-minute screen-off test is meaningless if a registration
 * renewed the flow every 108 s, so each dimension is tracked separately.
 * Thread-safe: every entry point is synchronized. Engines and the app
 * service feed one shared [SipDiagnostics] from their own threads
 * (ConnectivityManager callbacks, engine callbacks, the main thread);
 * [SipDiagnostics] serializes per instance.
 */
class SipDiagnosticsClock {
    private val markedAtMs = LinkedHashMap<SipDiagMarker, Long>()

    @Synchronized
    fun mark(marker: SipDiagMarker, nowMs: Long) {
        markedAtMs[marker] = nowMs
    }

    @Synchronized
    fun ageMs(marker: SipDiagMarker, nowMs: Long): Long? =
        markedAtMs[marker]?.let { (nowMs - it).coerceAtLeast(0L) }

    /** Present markers in declaration order, so rendered output is stable. */
    @Synchronized
    fun ages(nowMs: Long): List<Pair<SipDiagMarker, Long>> =
        SipDiagMarker.entries.mapNotNull { marker ->
            ageMs(marker, nowMs)?.let { marker to it }
        }
}

enum class SipDiagKind { CLOCK, ACCOUNT, REGISTRATION, REFRESH, TRANSPORT, TUNNEL }

enum class TransportState { OPENED, SUSPECT, CLOSED }

/**
 * Who ended (or may have ended) the transport. The app can only classify what
 * the stack tells it: an explicit policy/lifecycle teardown is known locally;
 * a socket error or a server-side close is inferred from the native failure
 * detail. [UNKNOWN] is honest, never a guess.
 */
enum class TransportCloseSource {
    /** The app itself removed/updated the account or rebound its route. */
    ENGINE_POLICY,

    /** Engine shutdown / account reset. */
    ENGINE_LIFETIME,

    /** Write/read/transaction error on the socket (timeout, io error, reset). */
    SOCKET_ERROR,

    /** The peer closed the connection (EOF / shutdown / BYE-like close). */
    SERVER_CLOSED,

    /** Failure without evidence of who closed: never promoted to a cause. */
    UNKNOWN,
}

/** Why a refresh/re-register was requested, from the app's own call sites. */
enum class RefreshTrigger {
    INITIAL,
    ACCOUNT_UPDATE,
    FOREGROUND,
    NETWORK_CHANGE,
    PUSH_WAKE,
    APP_REFRESH,
    RECOVERY,
}

/**
 * One diagnostic line. [fields] is ordered at construction so [render] is
 * deterministic and testable; values are single-line and sanitized.
 */
data class SipDiagRecord(
    val kind: SipDiagKind,
    val accountRef: String,
    val atMs: Long,
    val fields: List<Pair<String, String>>,
) {
    fun render(): String = buildString {
        append("diag ").append(kind.name.lowercase())
        if (accountRef.isNotEmpty()) append(" acct=").append(accountRef)
        append(" at_ms=").append(atMs)
        fields.forEach { (key, value) ->
            append(' ').append(key).append('=').append(value)
        }
    }
}

/**
 * Classified transport verdict for one native registration failure.
 * [state] is SUSPECT unless the detail names an actual close; a failed
 * transaction does not prove the socket is gone.
 */
data class TransportFailure(val state: TransportState, val source: TransportCloseSource)

/**
 * Classify a native registration failure detail (baresip bevent text,
 * Linphone error phrase/message) into who might have closed the transport.
 * Deliberately conservative and table-tested: an unparseable detail is
 * UNKNOWN, never SOCKET_ERROR by assumption.
 */
fun classifyTransportFailure(detail: String): TransportFailure {
    val text = detail.lowercase()
    fun has(vararg needles: String) = needles.any { it in text }
    return when {
        has("shutdown", "closed by remote", "closed by peer", "remote closed") ->
            TransportFailure(TransportState.CLOSED, TransportCloseSource.SERVER_CLOSED)
        has("connection reset", "broken pipe", "eof", "connection closed") ->
            TransportFailure(TransportState.CLOSED, TransportCloseSource.SOCKET_ERROR)
        has("io error", "timed out", "timeout", "connection refused", "unreachable", "110") ->
            TransportFailure(TransportState.SUSPECT, TransportCloseSource.SOCKET_ERROR)
        // A bare SIP status means the server answered: the transport carried it.
        Regex("""(^|\D)([3-6]\d\d)(\D|$)""").containsMatchIn(text) ->
            TransportFailure(TransportState.SUSPECT, TransportCloseSource.UNKNOWN)
        else -> TransportFailure(TransportState.SUSPECT, TransportCloseSource.UNKNOWN)
    }
}

/**
 * Route class as the app sees it, for per-account tunnel correlation (7.4
 * row 8). SOCKS5 is tested first: both engines route signaling through the
 * SOCKS plugin loopback when a SOCKS5 proxy is configured, even if the
 * embedded-Tailscale switch is also on (the switches are independent in the
 * editor; engine precedence is SOCKS loopback wins).
 */
fun routeClassOf(account: SipAccount): String = when {
    account.signalingProxyType.name == "SOCKS5" -> "socks-plugin"
    account.useEmbeddedTailscale -> "tsnet-relay"
    else -> "direct"
}

/**
 * Engine-neutral recorder. Both engines feed the same methods at the same
 * seams, so a B5 run reads one shape whatever engine was selected.
 *
 * [emit] is the app's existing log sink (the SIP log ring, gated by its own
 * setting); this class adds no logging framework of its own.
 */
class SipDiagnostics(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val emit: (SipDiagRecord) -> Unit = {},
    private val accountRefOf: (String) -> String = { it.take(6) },
) {
    val clock = SipDiagnosticsClock()

    private class AccountState {
        var transport: TransportState? = null
        var transportSource: TransportCloseSource? = null
        var openedAtMs: Long? = null
        var lastRegistrationAtMs: Long? = null
        var lastAcceptedAtMs: Long? = null
        var lastAttemptAtMs: Long? = null
        var requestedExpirySec: Int? = null
        var grantedExpirySec: Int? = null
        var engine: String = ""
    }

    private val accounts = HashMap<String, AccountState>()

    private fun state(accountId: String): AccountState =
        accounts.getOrPut(accountId) { AccountState() }

    private fun ref(accountId: String): String =
        if (accountId.isEmpty()) "" else accountRefOf(accountId)

    private fun record(
        kind: SipDiagKind,
        accountId: String,
        atMs: Long,
        fields: List<Pair<String, String>>,
    ): SipDiagRecord = SipDiagRecord(kind, ref(accountId), atMs, fields)

    private fun sanitize(value: String): String =
        value.replace('\r', ' ').replace('\n', ' ').trim().take(120).ifEmpty { "-" }

    /** Record one app clock marker plus every known age at that instant (7.6). */
    @Synchronized
    fun mark(marker: SipDiagMarker) {
        val now = nowMs()
        clock.mark(marker, now)
        val fields = mutableListOf("marker" to marker.name.lowercase())
        clock.ages(now).forEach { (m, age) ->
            fields += "${m.name.lowercase()}_age_ms" to age.toString()
        }
        emit(record(SipDiagKind.CLOCK, "", now, fields))
    }

    /** An account was applied to an engine (new or updated). */
    @Synchronized
    fun accountApplied(engine: String, account: SipAccount, atMs: Long = nowMs()) {
        val s = state(account.id)
        s.engine = engine
        s.requestedExpirySec = account.registerExpirySec
        emit(
            record(
                SipDiagKind.ACCOUNT, account.id, atMs,
                listOf(
                    "engine" to engine,
                    "action" to "applied",
                    "transport" to account.transport.name,
                    "route" to routeClassOf(account),
                    "req_exp_s" to account.registerExpirySec.toString(),
                    "granted_exp_s" to (s.grantedExpirySec?.toString() ?: "?"),
                    "keepalive_s" to account.keepAliveIntervalSec.toString(),
                    "enabled" to account.enabled.toString(),
                ),
            )
        )
    }

    /** An account was removed/disabled or its engine replaced it. */
    @Synchronized
    fun accountRemoved(accountId: String, atMs: Long = nowMs()) {
        val s = accounts.remove(accountId) ?: return
        if (s.transport == TransportState.CLOSED) return
        emit(
            record(
                SipDiagKind.TRANSPORT, accountId, atMs,
                listOf(
                    "engine" to s.engine,
                    "state" to TransportState.CLOSED.name.lowercase(),
                    "source" to TransportCloseSource.ENGINE_POLICY.name.lowercase(),
                    "since_open_ms" to (s.openedAtMs?.let { atMs - it } ?: -1L).toString(),
                ),
            )
        )
    }

    /** Engine instance shutdown: every tracked account's transport ends with it. */
    @Synchronized
    fun engineShutdown(engine: String, atMs: Long = nowMs()) {
        accounts.entries.filter { it.value.engine == engine }.map { it.key }.toList().forEach { id ->
            val s = accounts[id] ?: return@forEach
            if (s.transport != TransportState.CLOSED) {
                emit(
                    record(
                        SipDiagKind.TRANSPORT, id, atMs,
                        listOf(
                            "engine" to engine,
                            "state" to TransportState.CLOSED.name.lowercase(),
                            "source" to TransportCloseSource.ENGINE_LIFETIME.name.lowercase(),
                            "since_open_ms" to (s.openedAtMs?.let { atMs - it } ?: -1L).toString(),
                        ),
                    )
                )
            }
            accounts.remove(id)
        }
    }

    /** A refresh/re-register was requested, with the app-side trigger. */
    @Synchronized
    fun refreshRequested(accountId: String, trigger: RefreshTrigger, atMs: Long = nowMs()) {
        state(accountId).lastAttemptAtMs = atMs
        emit(
            record(
                SipDiagKind.REFRESH, accountId, atMs,
                listOf("trigger" to trigger.name.lowercase()),
            )
        )
    }

    /** A stack reported a granted expiry (only when the engine can see it). */
    @Synchronized
    fun grantedExpiry(accountId: String, grantedSec: Int) {
        state(accountId).grantedExpirySec = grantedSec
    }

    /**
     * One registration callback, identical for both engines. Emits the
     * registration record and, when it changes, the inferred transport record.
     */
    @Synchronized
    fun registrationChanged(
        engine: String,
        accountId: String,
        state: RegistrationState,
        detail: String,
        atMs: Long = nowMs(),
        answered: Boolean = false,
    ) {
        val s = state(accountId)
        s.engine = engine
        val sinceOk = s.lastAcceptedAtMs?.let { atMs - it }
        val interval = s.lastRegistrationAtMs?.let { atMs - it }
        s.lastRegistrationAtMs = atMs
        // REGISTRATION means "last registration callback (any state)" per the
        // marker contract; only SIGNALING_SUCCESS/TRANSPORT_ESTABLISHED are
        // success-only, so a run of failed re-registrations still shows a
        // fresh registration_age_ms distinct from signaling_success_age_ms.
        clock.mark(SipDiagMarker.REGISTRATION, atMs)
        // #1227: success-only markers need a server answer; send-time
        // REGISTERED (Refreshing) must never mark signaling success.
        if (state == RegistrationState.REGISTERED && answered) {
            s.lastAcceptedAtMs = atMs
            clock.mark(SipDiagMarker.SIGNALING_SUCCESS, atMs)
            clock.mark(SipDiagMarker.TRANSPORT_ESTABLISHED, atMs)
            if (s.transport != TransportState.OPENED) s.openedAtMs = atMs
        }
        emit(
            record(
                SipDiagKind.REGISTRATION, accountId, atMs,
                listOf(
                    "engine" to engine,
                    "state" to state.name.lowercase(),
                    "detail" to sanitize(detail),
                    "since_ok_ms" to (sinceOk ?: -1L).toString(),
                    "since_last_reg_ms" to (interval ?: -1L).toString(),
                    "req_exp_s" to (s.requestedExpirySec?.toString() ?: "?"),
                    "granted_exp_s" to (s.grantedExpirySec?.toString() ?: "?"),
                ),
            )
        )
        val failure = if (state == RegistrationState.ERROR) {
            classifyTransportFailure(detail)
        } else null
        val next = when {
            state == RegistrationState.REGISTERED && answered -> TransportState.OPENED
            failure != null -> failure.state
            else -> s.transport
        }
        val source = when {
            state == RegistrationState.REGISTERED && answered -> null
            failure != null -> failure.source
            else -> s.transportSource
        }
        if (next != null && (next != s.transport || source != s.transportSource)) {
            s.transport = next
            s.transportSource = source
            val transportFields = mutableListOf<Pair<String, String>>()
            transportFields += "engine" to engine
            transportFields += "state" to next.name.lowercase()
            source?.let { transportFields += "source" to it.name.lowercase() }
            transportFields += "since_open_ms" to
                (s.openedAtMs?.let { atMs - it } ?: -1L).toString()
            emit(record(SipDiagKind.TRANSPORT, accountId, atMs, transportFields))
        }
    }

    /** Tunnel/route state as the app sees it (7.4 rows 1 and 8). */
    @Synchronized
    fun tunnel(connected: Boolean, detail: String = "", atMs: Long = nowMs()) {
        emit(
            record(
                SipDiagKind.TUNNEL, "", atMs,
                listOf(
                    "connected" to connected.toString(),
                    "detail" to sanitize(detail),
                ),
            )
        )
    }
}
