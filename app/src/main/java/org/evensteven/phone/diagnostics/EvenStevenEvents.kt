package org.evensteven.phone.diagnostics

import android.os.SystemClock
import android.util.Log
import org.evensteven.phone.BuildConfig
import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventDispatcher
import org.evensteven.remotecontrol.EvenStevenEventJson
import org.evensteven.remotecontrol.EvenStevenEventRingBuffer
import org.evensteven.remotecontrol.EvenStevenEventSink

/**
 * Debug-only EvenSteven live-call event stream (issue #489, Steve priority).
 *
 * ONE logcat tag ([TAG]) and ONE emission path: every event is formatted by the
 * pure feature-api model ([EvenStevenEventJson]) and written as a single
 * `Log.i(TAG, json)` line, mirrored into a small in-memory ring for later
 * export. Release builds are inert: [setEnabled] is driven by
 * `BuildConfig.DEBUG` from [org.evensteven.phone.EvenStevenApp] and the
 * dispatcher drops every event while disabled (no logcat line, no ring entry).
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
        // Gated by the dispatcher's enabled flag (BuildConfig.DEBUG).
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
     * Called once from [org.evensteven.phone.EvenStevenApp.onCreate] with
     * `BuildConfig.DEBUG`. Release builds therefore emit nothing.
     */
    fun setEnabled(enabled: Boolean) {
        dispatcher.enabled = enabled
    }

    /**
     * Per-emission gate consulted by press/text paths (and available to
     * coordinator collectors): the effective switch is DEBUG && pref,
     * installed at app init. Default is DEBUG alone (tests may override).
     */
    var gateProvider: () -> Boolean = { BuildConfig.DEBUG }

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

    /** True in debug builds; lets callers skip building event-only state in release. */
    val compiledInDebug: Boolean get() = BuildConfig.DEBUG
}
