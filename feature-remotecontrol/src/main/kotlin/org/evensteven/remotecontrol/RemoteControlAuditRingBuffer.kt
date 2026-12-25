package org.evensteven.remotecontrol

/**
 * Transport over which a remote-control request reached the device
 * (issue arch-core #489, Slice B: "one pipeline, two transports").
 *
 * Both transports share ONE command pipeline and ONE audit ring buffer;
 * the transport is recorded per entry so the audit trail can answer
 * "which door did this come through?" without duplicating the pipeline.
 */
enum class RemoteControlTransport {
    /** Local ADB shell port-forward to the on-device loopback listener. */
    ADB_LOOPBACK,

    /** Embedded Tailscale (`tsnet`) node reachable only from the private tailnet. */
    TSNET,
}

/**
 * Final classification of one remote-control request, written to the audit
 * ring buffer after the pipeline decides. The set mirrors the pipeline's
 * outcome table: one accept, one idempotent-replay-accept, and every
 * fail-closed rejection reason. Rejections never mutate state; they only
 * appear here as evidence.
 */
enum class RemoteControlAuditOutcome {
    /** Signature, skew, state and guards all passed; the command ran. */
    ACCEPTED,

    /** Same requestId as an already-accepted command; treated as the first run (idempotency). */
    DUPLICATE_IDEMPOTENT,

    /** Remote control feature is disabled; the request was not processed. */
    REJECTED_DISABLED,

    /** Signature verification failed for [RemoteControlAuditEntry.keyId]. */
    REJECTED_SIGNATURE,

    /** Timestamp skew outside the allowed window. */
    REJECTED_SKEW,

    /** Anti-replay window rejected the request (nonce/timestamp already used). */
    REJECTED_REPLAY,

    /** Concurrent/contradictory request for the same resource. */
    REJECTED_CONFLICT,

    /** Emergency (safe mode) state forbids remote commands. */
    REJECTED_EMERGENCY,

    /** Request could not be parsed into the pipeline's request model. */
    REJECTED_MALFORMED,

    /**
     * Persisted handled-command store corrupt/unreadable at seed (#854 fail-closed):
     * accepts refused for every envelope until the store is repaired and the process
     * restarts; no command ran.
     */
    REJECTED_STORE_UNAVAILABLE,
}

/**
 * One immutable audit record for a remote-control request.
 *
 * Privacy contract (issue #489 Slice B): this entry carries ONLY
 * request metadata. There is deliberately NO raw payload, NO message
 * text, NO contact name, and NO target number field — the audit trail
 * must never become a second copy of sensitive content. The guard test
 * [RemoteControlAuditRingBufferTest.entry_carries_no_sensitive_content_fields]
 * asserts the field set structurally via reflection.
 *
 * [sequenceId] is assigned by the owning [RemoteControlAuditRingBuffer]
 * at record time and is unique per buffer instance (it never resets,
 * not even across [RemoteControlAuditRingBuffer.clear], so an audit id
 * is never reused). [timestampMs] is caller-supplied (testable clock)
 * and is NOT used for ordering: ring order is strict insertion order.
 */
data class RemoteControlAuditEntry(
    val sequenceId: Long,
    val timestampMs: Long,
    val requestId: String,
    val keyId: String,
    val transport: RemoteControlTransport,
    val action: String,
    val outcome: RemoteControlAuditOutcome,
    val durationMs: Long,
)

/**
 * Thread-safe bounded FIFO audit ring for remote-control requests
 * (issue arch-core #489, Slice B: "indicator/audit; off-by-default;
 * one pipeline two transports").
 *
 * Pure Kotlin/JVM: ZERO `android.*` imports and ZERO third-party JSON
 * dependencies — JSON is emitted by hand per RFC 8259 so the module
 * stays buildable and unit-testable on the plain JVM toolchain.
 *
 * Semantics:
 *  - Bounded: at most [capacity] entries are retained; recording into a
 *    full ring evicts the OLDEST entry first (strict FIFO wrap-around).
 *  - Monotonic: [RemoteControlAuditEntry.sequenceId] values are assigned
 *    under the same lock as insertion, so they are strictly increasing
 *    in record-call order, unique, and never reused (not even after
 *    [clear]) within this buffer instance.
 *  - Cumulative: [countsByOutcome] counts every recorded entry across
 *    the instance's lifetime, INCLUDING entries already evicted from
 *    the ring; eviction never lowers a counter. Only [clear] resets it.
 *  - Deterministic export: [toCanonicalJson] emits a fixed key order,
 *    fixed entry order (oldest-to-newest) and RFC 8259 string escaping
 *    (quotes, backslashes, and every control character U+0000..U+001F
 *    escaped; lone surrogates escaped as `\uXXXX` so the output is
 *    well-formed even for hostile request ids). The same buffer state
 *    always produces byte-identical output.
 *  - No sensitive content: the entry type has no payload, message,
 *    contact or target-number field, so no code path can log them here.
 */
class RemoteControlAuditRingBuffer(val capacity: Int = DEFAULT_CAPACITY) {

    init {
        require(capacity >= MIN_CAPACITY) {
            "capacity must be >= $MIN_CAPACITY (got $capacity)"
        }
    }

    private val lock = Any()
    private val ring = ArrayDeque<RemoteControlAuditEntry>(capacity)
    private var nextSequenceId: Long = 1L
    private var totalRecordedCounter: Long = 0L
    private val cumulativeOutcomeCounts = HashMap<RemoteControlAuditOutcome, Long>()

    /** Number of entries currently retained in the ring (0..[capacity]). */
    val size: Int
        get() = synchronized(lock) { ring.size }

    /** Total entries ever recorded on this instance (across eviction and [clear]s). */
    val totalRecorded: Long
        get() = synchronized(lock) { totalRecordedCounter }

    /**
     * Records one audit entry, assigning the next monotonically increasing
     * [RemoteControlAuditEntry.sequenceId]. If the ring is full the oldest
     * entry is evicted first (FIFO). Returns the stored entry (with its
     * assigned sequence id) so callers can correlate.
     */
    fun record(
        timestampMs: Long,
        requestId: String,
        keyId: String,
        transport: RemoteControlTransport,
        action: String,
        outcome: RemoteControlAuditOutcome,
        durationMs: Long,
    ): RemoteControlAuditEntry = synchronized(lock) {
        val entry = RemoteControlAuditEntry(
            sequenceId = nextSequenceId,
            timestampMs = timestampMs,
            requestId = requestId,
            keyId = keyId,
            transport = transport,
            action = action,
            outcome = outcome,
            durationMs = durationMs,
        )
        nextSequenceId++
        if (ring.size == capacity) {
            ring.removeFirst() // FIFO eviction of the oldest entry
        }
        ring.addLast(entry)
        totalRecordedCounter++
        cumulativeOutcomeCounts[outcome] = (cumulativeOutcomeCounts[outcome] ?: 0L) + 1L
        entry
    }

    /**
     * Current ring contents, oldest-to-newest (insertion order), as an
     * immutable defensive copy (a later [record] or [clear] never mutates
     * a previously returned snapshot). Never contains more than [capacity]
     * entries.
     */
    fun snapshot(): List<RemoteControlAuditEntry> = synchronized(lock) {
        java.util.Collections.unmodifiableList(java.util.ArrayList(ring))
    }

    /**
     * Cumulative per-outcome counters for every entry ever recorded on this
     * instance (survives eviction; reset only by [clear]). The returned map
     * contains every [RemoteControlAuditOutcome] exactly once, in enum
     * declaration order, and is immutable.
     */
    fun countsByOutcome(): Map<RemoteControlAuditOutcome, Long> = synchronized(lock) {
        val counts = LinkedHashMap<RemoteControlAuditOutcome, Long>()
        for (outcome in RemoteControlAuditOutcome.entries) {
            counts[outcome] = cumulativeOutcomeCounts[outcome] ?: 0L
        }
        java.util.Collections.unmodifiableMap(counts)
    }

    /** Empties the ring and resets counters. Sequence ids are NOT reused. */
    fun clear() = synchronized(lock) {
        ring.clear()
        cumulativeOutcomeCounts.clear()
        totalRecordedCounter = 0L
    }

    /**
     * Deterministic RFC 8259 JSON export of the current ring state.
     *
     * Shape (fixed key order; entries oldest-to-newest):
     * ```
     * {"schemaVersion":1,"capacity":N,"totalRecorded":M,
     *  "entries":[{"sequenceId":1,"timestampMs":1700,"requestId":"...","keyId":"...",
     *              "transport":"ADB_LOOPBACK","action":"...","outcome":"ACCEPTED",
     *              "durationMs":12}, ...]}
     * ```
     * All strings are RFC 8259 escaped: `"` -> `\"`, `\` -> `\\`, control
     * characters U+0000..U+001F -> `\b` `\t` `\n` `\f` `\r` or `\u00xx`
     * (lowercase hex), lone surrogate code units -> `\uxxxx`. Numbers are
     * emitted as plain integers (RFC 8259 grammar; no exponents, no leading
     * zeros). The output contains no user content except the escaped
     * requestId/keyId/action strings, which carry no raw payload by design.
     */
    fun toCanonicalJson(): String = synchronized(lock) {
        val sb = StringBuilder(INITIAL_JSON_CAPACITY)
        sb.append("{\"schemaVersion\":1,\"capacity\":").append(capacity)
        sb.append(",\"totalRecorded\":").append(totalRecordedCounter)
        sb.append(",\"entries\":[")
        var first = true
        for (entry in ring) {
            if (!first) sb.append(',')
            first = false
            sb.append("{\"sequenceId\":").append(entry.sequenceId)
            sb.append(",\"timestampMs\":").append(entry.timestampMs)
            sb.append(",\"requestId\":").append(escapeJsonString(entry.requestId))
            sb.append(",\"keyId\":").append(escapeJsonString(entry.keyId))
            sb.append(",\"transport\":\"").append(entry.transport.name).append('"')
            sb.append(",\"action\":").append(escapeJsonString(entry.action))
            sb.append(",\"outcome\":\"").append(entry.outcome.name).append('"')
            sb.append(",\"durationMs\":").append(entry.durationMs)
            sb.append('}')
        }
        sb.append("]}")
        sb.toString()
    }

    companion object {
        /** Default retention: 256 entries (~1 page of evidence for the indicator/audit slice). */
        const val DEFAULT_CAPACITY: Int = 256

        const val MIN_CAPACITY: Int = 1

        private const val INITIAL_JSON_CAPACITY: Int = 256

        /**
         * RFC 8259 string escaping, including the defense against lone
         * surrogate code units (a lone surrogate emitted raw would be
         * invalid UTF-8 on the wire; escaped it stays well-formed).
         */
        internal fun escapeJsonString(value: String): String {
            val sb = StringBuilder(value.length + 2)
            sb.append('"')
            var i = 0
            val n = value.length
            while (i < n) {
                val c = value[i]
                when {
                    c == '"' -> sb.append("\\\"")
                    c == '\\' -> sb.append("\\\\")
                    c == '\b' -> sb.append("\\b")
                    c == '\t' -> sb.append("\\t")
                    c == '\n' -> sb.append("\\n")
                    c == '\u000C' -> sb.append("\\f")
                    c == '\r' -> sb.append("\\r")
                    c < ' ' -> { // other control chars U+0000..U+001F
                        sb.append("\\u")
                        appendLowercaseHex4(sb, c.code)
                    }
                    c.isHighSurrogate() && (i + 1 >= n || !value[i + 1].isLowSurrogate()) -> {
                        // lone high surrogate: escape as-is to keep output well-formed
                        sb.append("\\u")
                        appendLowercaseHex4(sb, c.code)
                    }
                    c.isLowSurrogate() && (i == 0 || !value[i - 1].isHighSurrogate()) -> {
                        // lone low surrogate: escape as-is
                        sb.append("\\u")
                        appendLowercaseHex4(sb, c.code)
                    }
                    else -> sb.append(c)
                }
                i++
            }
            sb.append('"')
            return sb.toString()
        }

        private fun appendLowercaseHex4(sb: StringBuilder, code: Int) {
            // Appends ONLY the 4 lowercase hex digits; callers have already
            // emitted the "\u" escape prefix.
            sb.append(HEX_DIGITS[(code shr 12) and 0xF])
            sb.append(HEX_DIGITS[(code shr 8) and 0xF])
            sb.append(HEX_DIGITS[(code shr 4) and 0xF])
            sb.append(HEX_DIGITS[code and 0xF])
        }

        private val HEX_DIGITS = "0123456789abcdef".toCharArray()
    }
}

/**
 * Pure state for Steve's REMOTE CONTROL notification indicator
 * (issue arch-core #489, Slice B: the indicator is non-dismissable and
 * off-by-default).
 *
 * Invariant (the reason this model exists): [indicatorRequired] is ALWAYS
 * `true` whenever [isEnabled] is `true` — regardless of session count,
 * transports or recent requests. A user must not be able to dismiss the
 * indicator by touching the notification while remote control is on; only
 * disabling the feature clears it. Symmetrically, when [isEnabled] is
 * `false` the indicator is never required (off-by-default).
 *
 * This is a pure JVM data model with a pure reducer
 * ([RemoteControlIndicatorReducer]); it carries NO android.* types, so the
 * invariant is unit-testable without a device. The Android layer is
 * expected to map `indicatorRequired == true` onto a START_NONDismissable
 * notification; the model itself cannot be talked out of the invariant.
 */
data class RemoteControlSessionIndicatorState(
    val isEnabled: Boolean = false,
    val activeSessionCount: Int = 0,
    val activeTransports: Set<RemoteControlTransport> = emptySet(),
    val lastRequestMs: Long? = null,
    /**
     * Internal bookkeeping: per-transport open-session tallies, maintained
     * by [RemoteControlIndicatorReducer] so [activeSessionCount] and
     * [activeTransports] stay mutually consistent under interleaved
     * open/close. Treat as read-only outside the reducer.
     */
    val sessionsByTransport: Map<RemoteControlTransport, Int> = emptyMap(),
) {
    /**
     * TRUE whenever the REMOTE CONTROL indicator must be visible.
     *
     * Invariant: `indicatorRequired == isEnabled`. Enforced here in the
     * data model itself (not in the reducer, not in Android code) so that
     * no future code path can silently make the indicator dismissable:
     * there is no state combination with `isEnabled == true` that yields
     * `indicatorRequired == false`.
     */
    val indicatorRequired: Boolean
        get() = isEnabled

    companion object {
        /** The canonical off-by-default starting state. */
        val INITIAL: RemoteControlSessionIndicatorState =
            RemoteControlSessionIndicatorState()
    }
}

/**
 * Events driving [RemoteControlIndicatorReducer]. Pure JVM sealed type.
 */
sealed class RemoteControlIndicatorEvent {
    /** User turned remote control on (off-by-default feature). */
    data object Enabled : RemoteControlIndicatorEvent()

    /** User turned remote control off; the indicator clears with it. */
    data object Disabled : RemoteControlIndicatorEvent()

    /** One remote-control session opened on [transport]. */
    data class SessionOpened(val transport: RemoteControlTransport) : RemoteControlIndicatorEvent()

    /** One remote-control session closed on [transport]. */
    data class SessionClosed(val transport: RemoteControlTransport) : RemoteControlIndicatorEvent()

    /** A request was observed on the pipeline at [timestampMs] (audited upstream). */
    data class RequestObserved(val timestampMs: Long) : RemoteControlIndicatorEvent()
}

/**
 * Pure reducer for [RemoteControlSessionIndicatorState].
 *
 * All transitions are total functions (state, event) -> state; no
 * side effects, no clocks, no android.* types. [SessionClosed] never
 * drives the session count negative, and a transport leaves
 * [RemoteControlSessionIndicatorState.activeTransports] only when its
 * last open session closes. [Disabled] resets to the canonical
 * [RemoteControlSessionIndicatorState.INITIAL] state. Every returned
 * state with `isEnabled == true` keeps `indicatorRequired == true`.
 */
object RemoteControlIndicatorReducer {

    fun reduce(
        state: RemoteControlSessionIndicatorState,
        event: RemoteControlIndicatorEvent,
    ): RemoteControlSessionIndicatorState = when (event) {
        is RemoteControlIndicatorEvent.Enabled -> state.copy(isEnabled = true)

        is RemoteControlIndicatorEvent.Disabled ->
            RemoteControlSessionIndicatorState.INITIAL // off-by-default reset

        is RemoteControlIndicatorEvent.SessionOpened -> {
            val tally = state.sessionsByTransport[event.transport] ?: 0
            state.copy(
                activeSessionCount = state.activeSessionCount + 1,
                activeTransports = state.activeTransports + event.transport,
                sessionsByTransport = state.sessionsByTransport +
                    (event.transport to tally + 1),
            )
        }

        is RemoteControlIndicatorEvent.SessionClosed -> {
            val tally = state.sessionsByTransport[event.transport] ?: 0
            val nextTally = (tally - 1).coerceAtLeast(0)
            val nextSessions = if (nextTally == 0) {
                state.sessionsByTransport - event.transport
            } else {
                state.sessionsByTransport + (event.transport to nextTally)
            }
            state.copy(
                activeSessionCount = (state.activeSessionCount - 1).coerceAtLeast(0),
                activeTransports = nextSessions.keys,
                sessionsByTransport = nextSessions,
            )
        }

        is RemoteControlIndicatorEvent.RequestObserved -> state.copy(
            lastRequestMs = event.timestampMs,
        )
    }
}
