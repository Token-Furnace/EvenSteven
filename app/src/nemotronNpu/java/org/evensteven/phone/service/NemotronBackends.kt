package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/** Lab NPU build (`-PnemotronNpuLibs`, #834): NPU first, CPU engine as fallback. */
fun nemotronBackends(context: Context, sink: CaptionSink): List<Transcriber> =
    listOf(NpuOrCpuTranscriber(context, sink))
