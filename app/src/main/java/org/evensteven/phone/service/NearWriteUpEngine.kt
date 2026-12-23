package org.evensteven.phone.service

import org.evensteven.phone.model.WriteUpFailure

interface NearWriteUpEngine {
    fun transcribe(audio: Sequence<TimedPcm>, cancelled: () -> Boolean): WriteUpResult
}

class TimedPcm(val tMs: Long, val samples: ShortArray)

class WriteUpLine(val tMs: Long, val text: String)

sealed interface WriteUpResult {
    /** [unheard]: times at which there was speech-like sound but no text came out. */
    class Done(val lines: List<WriteUpLine>, val unheard: List<LongRange> = emptyList()) : WriteUpResult
    object Cancelled : WriteUpResult
    /** [failure] says why, when the engine already knows; null is mapped by the runner. */
    class Failed(val reason: String, val failure: WriteUpFailure? = null) : WriteUpResult
}
