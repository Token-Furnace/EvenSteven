package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/** CPU lab engine of `-PnemotronSherpaAar` builds without `-PnemotronNpuLibs` (#834). */
fun nemotronBackends(context: Context, sink: CaptionSink): List<Transcriber> =
    listOf(NemotronTranscriber(context, sink))
