package org.evensteven.flightrecorder

/**
 * Injectable clock for the flight recorder (issue #744 slice 1, spec B.3):
 * the segment ring ages segments and the writer's flush timer read time from
 * here so tests can fake it.
 */
fun interface FlightClock {
    /** Current time in milliseconds since the epoch, UTC. */
    fun nowMs(): Long

    companion object {
        /** The real wall clock. */
        val system: FlightClock = FlightClock { System.currentTimeMillis() }
    }
}
