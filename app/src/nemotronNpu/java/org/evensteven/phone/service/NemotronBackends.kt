package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/** Every build except engine-free and F-Droid (#834): the NPU service is the only caption engine. */
fun nemotronBackends(context: Context, sink: CaptionSink): List<Transcriber> =
    listOf(NpuTranscriber(context, sink))
