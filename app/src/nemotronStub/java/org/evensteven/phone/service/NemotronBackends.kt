package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/** Engine-free and F-Droid builds carry no caption engine (#834). */
fun nemotronBackends(context: Context, sink: CaptionSink): List<Transcriber> = emptyList()
