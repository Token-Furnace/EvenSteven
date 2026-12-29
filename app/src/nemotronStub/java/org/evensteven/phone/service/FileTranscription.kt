package org.evensteven.phone.service

import android.content.Context
import java.io.Closeable
import java.io.File
import org.evensteven.phone.service.filetranscription.FileTranscript

/** Engine-free and F-Droid builds (#834) have no speech engine. */
fun transcribeFile(context: Context, wav: File, callActive: () -> Boolean): FileTranscript =
    FileTranscript.Failed(FileTranscript.Reason.UNSUPPORTED)

fun holdSpeechEngine(context: Context): Closeable = Closeable {}
