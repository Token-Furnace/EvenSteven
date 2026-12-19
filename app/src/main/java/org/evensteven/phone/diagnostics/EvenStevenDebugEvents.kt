package org.evensteven.phone.diagnostics

import android.os.SystemClock
import android.util.Log
import org.evensteven.phone.BuildConfig
import org.evensteven.remotecontrol.EvenStevenEventDispatcher
import org.evensteven.remotecontrol.EvenStevenEventJson
import org.evensteven.remotecontrol.EvenStevenEventSink

/**
 * Issue #489 debug event stream: T2-local placeholder for Track 1's Android
 * emitter (`org.evensteven.phone.diagnostics.EvenStevenEvents`).
 *
 * T1 had not landed its app-side emitter in this worktree when T2 was written,
 * so this object provides the same seam the coordinator and in-call screen
 * need: one [EvenStevenEventDispatcher] with real clocks, a Logcat sink and a
 * `BuildConfig.DEBUG` gate. In release builds [EvenStevenEventDispatcher.enabled]
 * is false and every emit is a no-op, so the stream is inert.
 *
 * MERGE NOTE for the coordinator: when T1's `EvenStevenEvents` emitter is
 * merged, delete this file and point [EvenStevenCallDiff] consumers /
 * [EvenStevenFrameObserver] / `UnifiedCallCoordinator` at T1's dispatcher.
 * The placeholder deliberately owns no model types and no event names, so the
 * swap is a one-line reference change.
 */
object EvenStevenDebugEvents {

    /** Single logcat tag for the whole stream (eventmap-logger.md). */
    const val TAG: String = "EvenStevenEvent"

    val dispatcher: EvenStevenEventDispatcher by lazy {
        EvenStevenEventDispatcher(
            sink = EvenStevenEventSink { event ->
                if (BuildConfig.DEBUG) Log.i(TAG, EvenStevenEventJson.toJson(event))
            },
            clock = { SystemClock.elapsedRealtime() },
            wallClock = { System.currentTimeMillis() },
            enabled = BuildConfig.DEBUG,
        )
    }
}
