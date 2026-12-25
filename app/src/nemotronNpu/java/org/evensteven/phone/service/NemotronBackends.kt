package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/** NPU captions build (`-PnpuCaptions`, #834): the NPU service is the only Nemotron engine. */
fun nemotronBackends(context: Context, sink: CaptionSink): List<Transcriber> =
    listOf(NpuTranscriber(context, sink))
