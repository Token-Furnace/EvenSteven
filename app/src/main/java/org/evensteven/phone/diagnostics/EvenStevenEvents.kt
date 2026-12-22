package org.evensteven.phone.diagnostics

import android.os.SystemClock
import android.util.Log
import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventDispatcher
import org.evensteven.remotecontrol.EvenStevenEventJson
import org.evensteven.remotecontrol.EvenStevenEventRingBuffer
import org.evensteven.remotecontrol.EvenStevenEventSink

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
 */
object EvenStevenEvents {

    const val TAG: String = "EvenStevenEvent"

    private val ring = EvenStevenEventRingBuffer(capacity = RING_CAPACITY)

    /** Test seam: when set, replaces the logcat write (ring still records). */
    internal var sinkOverride: EvenStevenEventSink? = null

    private val logcatSink = EvenStevenEventSink { event ->
        ring.record(event)
        // Gated by the dispatcher's enabled flag (runtime master switch).
        val override = sinkOverride
        if (override != null) override.emit(event) else Log.i(TAG, EvenStevenEventJson.toJson(event))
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

    /** Canonical JSON of the retained ring, for a future debug export surface. */
    fun recentEventsJson(): String = ring.toCanonicalJson()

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

    fun clear() {
        ring.clear()
    }

    private const val RING_CAPACITY = 256
}
