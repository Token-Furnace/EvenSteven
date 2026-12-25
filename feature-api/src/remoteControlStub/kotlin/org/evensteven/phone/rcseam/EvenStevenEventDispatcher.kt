package org.evensteven.phone.rcseam

// Play-variant stub (#remote-removal): the dispatcher drops every event.
// Lab compiles the real dispatcher from org.evensteven.remotecontrol.

class EvenStevenEventDispatcher(
    private val sink: EvenStevenEventSink,
    private val clock: () -> Long = { 0L },
    private val wallClock: () -> Long = { 0L },
    enabled: Boolean = true,
) {
    @Volatile
    var enabled: Boolean = enabled

    fun emit(event: EvenStevenEvent): EvenStevenEvent? = null

    fun press(
        tag: String,
        screen: String? = null,
        before: String? = null,
        after: String? = null,
        key: String? = null,
    ): EvenStevenEvent? = null

    fun text(
        kind: String,
        text: String,
        screen: String? = null,
    ): EvenStevenEvent? = null

    fun callState(
        phase: String,
        previousPhase: String? = null,
        changed: String? = null,
        reason: String? = null,
        engine: String? = null,
        screen: String? = null,
    ): EvenStevenEvent? = null

    fun stats(
        stats: EvenStevenEvent.Stats,
        screen: String? = null,
    ): EvenStevenEvent? = null

    fun frame(
        stream: EvenStevenFrameStream,
        kind: String,
        fps: Float? = null,
        sinceMs: Long? = null,
        screen: String? = null,
    ): EvenStevenEvent? = null

    fun audioRoute(
        requested: String? = null,
        playback: String? = null,
        capture: String? = null,
        screen: String? = null,
    ): EvenStevenEvent? = null

    fun mic(
        muted: Boolean,
        available: Boolean? = null,
        screen: String? = null,
    ): EvenStevenEvent? = null
}
