package org.evensteven.phone.diagnostics

import android.os.SystemClock
import android.util.Log
import org.evensteven.phone.rcseam.EvenStevenEventPage
import org.evensteven.phone.rcseam.EvenStevenCaption
import org.evensteven.phone.rcseam.EvenStevenEvent
import org.evensteven.phone.rcseam.EvenStevenEventDispatcher
import org.evensteven.phone.rcseam.EvenStevenEventJson
import org.evensteven.phone.rcseam.EvenStevenEventRingBuffer
import org.evensteven.phone.rcseam.EvenStevenEventSanitizer
import org.evensteven.phone.rcseam.EvenStevenEventSink

/**
 * EvenSteven live-call event stream (issue #489, Steve priority; #624 HOLD rework).
 *
 * ONE app, ONE build: the stream exists in every variant and ONE logcat tag
 * ([TAG]) with ONE emission path - every event is formatted by the pure
 * feature-api model ([EvenStevenEventJson]) and written as a single
 * `Log.i(TAG, json)` line, mirrored into a small in-memory ring for later
 * export. The runtime master switch (pref [debugEventStreamEnabled], OFF by
 * default) is the single source of truth: while disabled the dispatcher drops
 * every event in every variant (no logcat line, no ring entry). It is enabled
 * by the person-at-phone toggle ([SettingsRepository.setDebugEventStreamEnabled],
 * uiapi's visible toggle) or auto-enabled by an authenticated remote-control
 * session (#507 pattern); it auto-offs when that session ends or the switch is
 * turned off.
 *
 * There is deliberately NO new logging facade and no file/network sink: the
 * existing policy is that SIP diagnostics stay in memory/logcat only
 * (docs/DATA-FLOW.md). Free text is sanitized by the feature-api sanitizer
 * before it enters an event; DTMF presses never carry the digit.
 *
 * Caption events (#834) follow the same master switch plus one more gate -
 * captions must be enabled for the call:
 *
 * | condition                          | caption events                        |
 * |------------------------------------|---------------------------------------|
 * | captions OFF for the call          | none of any kind (store + pipeline)    |
 * | captions ON, master switch OFF     | none (dispatcher drops at emission)    |
 * | captions ON, master switch ON      | ring + metadata-only logcat line      |
 * | + authenticated events.poll client | full text in the signed API response  |
 * | authenticated session ends         | switch auto-offs; nothing new served  |
 *
 * The ring keeps caption events verbatim (it is memory only and feeds the
 * authenticated transport); the logcat line is always redacted.
 */
object EvenStevenEvents {

    const val TAG: String = "EvenStevenEvent"

    private val ring = EvenStevenEventRingBuffer(capacity = RING_CAPACITY)

    /** Test seam: when set, replaces the logcat write (ring still records). */
    internal var sinkOverride: EvenStevenEventSink? = null

    private val logcatSink = EvenStevenEventSink { event ->
        // The ring keeps the event verbatim (the authenticated transport feed
        // reads it); a logcat line must never become a second copy of
        // personal content, so the logged form is redacted (#834 caption text).
        ring.record(event)
        // Gated by the dispatcher's enabled flag (runtime master switch).
        val override = sinkOverride
        if (override != null) {
            override.emit(event)
        } else {
            Log.i(TAG, EvenStevenEventJson.toJson(EvenStevenEventSanitizer.redactForLog(event)))
        }
    }

    /** Test seam: overrides the monotonic clock (JVM tests stub SystemClock). */
    internal var monoClockForTest: (() -> Long)? = null

    internal val dispatcher = EvenStevenEventDispatcher(
        sink = logcatSink,
        clock = { monoClockForTest?.invoke() ?: SystemClock.elapsedRealtime() },
        wallClock = { System.currentTimeMillis() },
        enabled = false,
    )

    val enabled: Boolean get() = dispatcher.enabled

    /**
     * Flipped at app init to the runtime master switch and re-synced by
     * [org.evensteven.phone.data.SettingsRepository.setDebugEventStreamEnabled]
     * whenever the switch changes. While false the dispatcher drops every
     * event in every variant.
     */
    fun setEnabled(enabled: Boolean) {
        dispatcher.enabled = enabled
    }

    /**
     * Per-emission gate consulted by press/text paths (and available to
     * coordinator collectors): the runtime master switch installed at app
     * init. Fail-closed default OFF (tests may override).
     */
    var gateProvider: () -> Boolean = { false }

    fun isGateEnabled(): Boolean = gateProvider()

    /** Canonical JSON of the retained ring, for a future debug export surface.
     *  Gated by the same master switch as the live feed: while the stream is
     *  off it returns an empty ring instead of dumping retained history. */
    fun recentEventsJson(): String =
        if (isGateEnabled()) ring.toCanonicalJson()
        else EvenStevenEventRingBuffer.emptyCanonicalJson(RING_CAPACITY)

    fun press(
        tag: String,
        before: String? = null,
        after: String? = null,
        key: String? = null,
        screen: String = "incall",
    ): EvenStevenEvent? = if (gateProvider()) dispatcher.press(tag, screen, before, after, key) else null

    fun text(
        kind: String,
        text: String,
        screen: String = "app",
    ): EvenStevenEvent? = if (gateProvider()) dispatcher.text(kind, text, screen) else null

    /**
     * #834 caption event: the transport feed's entry point for the caption
     * pipeline. Consults the same master-switch gate as every other app-side
     * emission; the caller (CaptionPipeline) already enforces "captions on for
     * this call". The ring keeps the full event; the logcat line is redacted.
     */
    fun caption(event: EvenStevenCaption): EvenStevenEvent? =
        if (gateProvider()) dispatcher.emit(event) else null

    /**
     * One page of ring events for the authenticated `events.poll` remote
     * action (#834). While the master switch is off nothing is served: an
     * authenticated session auto-enables it, so a poller normally sees
     * events, and a disabled stream can never hand out stale caption text to
     * a later session.
     */
    fun pollEvents(
        after: Long,
        max: Int,
        waitMs: Long,
    ): EvenStevenEventPage =
        if (!isGateEnabled()) {
            EvenStevenEventPage(after, after, 0L, emptyList())
        } else {
            ring.poll(after, max, waitMs)
        }

    fun clear() {
        ring.clear()
    }

    private const val RING_CAPACITY = 256
}
