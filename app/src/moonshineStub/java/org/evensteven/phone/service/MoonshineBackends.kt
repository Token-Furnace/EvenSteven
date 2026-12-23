package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/**
 * Moonshine backend catalog for builds WITHOUT `-PmoonshineEngine` (#834).
 *
 * No Moonshine engine is compiled into this build (the AAR and the real
 * backend sources are absent by construction), so the catalog is empty and
 * the captions engine resolves MOONSHINE as unavailable with an honest
 * reason. This stub and the full catalog in the moonshine source tree expose
 * the same function; exactly one of them is on a build's source path.
 */
fun moonshineBackends(context: Context, sink: CaptionSink): List<Transcriber> = emptyList()

/**
 * Whether this build carries the real Moonshine engine (for honest settings
 * availability). Always false in the stub build.
 */
fun moonshineEngineBundled(): Boolean = false

/** No Moonshine model can be present in a build without the engine. */
fun moonshineModelPresent(context: Context): Boolean = false

/** Nothing can write up a saved own side in a build without the engine. */
fun nearWriteUpEngine(context: Context): NearWriteUpEngine? = null

/** Nothing to measure in a build without the engine. */
fun captionSpeedCheck(context: Context): CaptionSpeedCheck? = null
