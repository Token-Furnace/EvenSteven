package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/** Builds without `-PnemotronSherpaAar` carry no Nemotron engine (#834). */
fun nemotronBackends(context: Context, sink: CaptionSink): List<Transcriber> = emptyList()
