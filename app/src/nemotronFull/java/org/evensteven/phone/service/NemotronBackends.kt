package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/** The lab engine of `-PnemotronSherpaAar` builds (#834); its stub twin returns nothing. */
fun nemotronBackends(context: Context, sink: CaptionSink): List<Transcriber> =
    listOf(NemotronTranscriber(context, sink))

/** Whether this build carries the real Nemotron engine (honest settings availability). */
fun nemotronEngineBundled(): Boolean = true
