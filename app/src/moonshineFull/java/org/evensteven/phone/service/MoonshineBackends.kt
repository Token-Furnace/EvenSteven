package org.evensteven.phone.service

import android.content.Context
import android.os.SystemClock
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/**
 * Moonshine backend catalog for `-PmoonshineEngine` builds (#834): the real
 * PUSH backend, one [MoonshineTranscriber] (one native Transcriber, two
 * streams). This file and its stub twin expose the same function; exactly one
 * is on a build's source path.
 */
fun moonshineBackends(context: Context, sink: CaptionSink): List<Transcriber> =
    listOf(
        MoonshineTranscriber(
            context = context,
            sink = sink,
            nowMs = SystemClock::elapsedRealtime,
        )
    )

/** Whether this build carries the real Moonshine engine (honest settings availability). */
fun moonshineEngineBundled(): Boolean = true

/** Whether the Moonshine model files are present (bundled in the APK or staged). */
fun moonshineModelPresent(context: Context): Boolean {
    val files = MoonshineModelFiles(context.applicationContext)
    return files.isStaged() || files.isBundled()
}
