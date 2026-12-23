package org.evensteven.phone.service

interface NearWriteUpEngine {
    fun transcribe(audio: Sequence<TimedPcm>, cancelled: () -> Boolean): WriteUpResult
}

class TimedPcm(val tMs: Long, val samples: ShortArray)

class WriteUpLine(val tMs: Long, val text: String)

sealed interface WriteUpResult {
    class Done(val lines: List<WriteUpLine>) : WriteUpResult
    object Cancelled : WriteUpResult
    class Failed(val reason: String) : WriteUpResult
}
