package org.evensteven.phone.service

import android.content.Context
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber

/** Builds without `-PnemotronSherpaAar` carry no Nemotron engine (#834). */
fun nemotronBackends(context: Context, sink: CaptionSink): List<Transcriber> = emptyList()

/** Whether this build carries the real Nemotron engine (honest settings availability). */
fun nemotronEngineBundled(): Boolean = false

/** Nothing to measure in a build without the Nemotron engine. */
fun nemotronCaptionSpeedCheck(context: Context): CaptionSpeedCheck? = null
