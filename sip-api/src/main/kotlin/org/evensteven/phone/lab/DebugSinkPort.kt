package org.evensteven.phone.lab

/**
 * Mid-call switch between the soundcards and the lab files, implemented by an
 * engine that has a file mode. Registered in DEBUG builds only; the picker row
 * that calls it lives in `app/src/debug`, so release builds have no caller.
 */
interface DebugSinkPort {
    /** True for a live OUTGOING call to the PBX echo test ([LabAudioGate.callRefusal]). */
    fun canSwitch(callKey: String): Boolean

    /** Feeds [callKey] from [config]'s source file and records its downlink. */
    fun switchOn(callKey: String, config: LabAudioConfig): Boolean

    /** Returns [callKey] to the microphone and the speaker/headset. */
    fun switchOff(callKey: String): Boolean

    companion object {
        @Volatile
        var current: DebugSinkPort? = null
    }
}
