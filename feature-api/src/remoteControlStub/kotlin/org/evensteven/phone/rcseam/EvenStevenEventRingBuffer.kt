package org.evensteven.phone.rcseam

// Play-variant stub (#remote-removal): the ring/dispatcher vocabulary is
// identical, every member is a no-op that drops events. The lab build
// compiles the real classes from org.evensteven.remotecontrol (aliases in
// StreamSeamAliases), so lab behaviour is unchanged.

fun interface EvenStevenEventSink {
    fun emit(event: EvenStevenEvent)
}

object EvenStevenNoOpEventSink : EvenStevenEventSink {
    override fun emit(event: EvenStevenEvent) = Unit
}

class EvenStevenEventRingBuffer(val capacity: Int = DEFAULT_CAPACITY) {
    data class EventPage(
        val firstIndex: Long,
        val nextIndex: Long,
        val lost: Long,
        val events: List<EvenStevenEvent>,
    )

    val size: Int get() = 0
    val totalRecorded: Long get() = 0L

    fun record(event: EvenStevenEvent): EvenStevenEvent = event

    fun snapshot(): List<EvenStevenEvent> = emptyList()

    fun page(after: Long, max: Int): EventPage =
        EventPage(firstIndex = 0L, nextIndex = 0L, lost = 0L, events = emptyList())

    fun poll(after: Long, max: Int, waitMs: Long): EventPage =
        EventPage(firstIndex = 0L, nextIndex = 0L, lost = 0L, events = emptyList())

    fun clear() {}

    fun toCanonicalJson(): String = "{\"schemaVersion\":1,\"capacity\":$capacity,\"totalRecorded\":0,\"events\":[]}"

    fun asSink(): EvenStevenEventSink = EvenStevenNoOpEventSink

    companion object {
        const val DEFAULT_CAPACITY: Int = 256

        fun emptyCanonicalJson(capacity: Int = DEFAULT_CAPACITY): String =
            "{\"schemaVersion\":1,\"capacity\":$capacity,\"totalRecorded\":0,\"events\":[]}"
    }
}
