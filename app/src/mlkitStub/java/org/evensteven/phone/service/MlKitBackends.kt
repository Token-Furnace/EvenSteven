package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionListener

/**
 * ML Kit backend catalog for builds WITHOUT `-PmlkitEngine` (#834).
 *
 * No ML Kit engine is compiled into this build (the Google artifact and the
 * real backend sources are absent by construction), so the catalog is empty
 * and the captions engine resolves ML Kit as unavailable with an honest
 * reason. This stub and the full catalog in the mlkit source tree expose the
 * same functions; exactly one of them is on a build's source path.
 */
fun mlKitBackends(
    context: Context,
    sink: CaptionSink,
    listener: TranscriptionListener,
    generation: () -> Long,
    /** #834 NPU gate: live captions only on phones with a supported NPU. */
    supported: () -> Boolean = LiveCaptionsSupport::supported,
): List<Transcriber> = emptyList()

/** Whether this build carries the ML Kit ASR engine (always false in the stub). */
fun mlKitEngineBundled(): Boolean = false

/** Runtime ML Kit availability per mode: nothing to probe in a build without ML Kit. */
fun mlKitModeAvailability(): MlKitModeAvailability = MlKitModeAvailability.UNKNOWN
