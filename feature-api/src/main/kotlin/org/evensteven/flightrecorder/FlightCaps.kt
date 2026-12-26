package org.evensteven.flightrecorder

/**
 * Storage caps of the flight-recorder ring (issue #744 slice 1, spec B.3).
 *
 * All cap constants live HERE, in one place: the default 32 MiB total / 72 h
 * oldest-first delete, the owner-raised options (32/128/512 MiB, 3/7/14 days)
 * and the 1 MiB segment size. When either cap is passed the oldest segment is
 * deleted first.
 */
data class FlightCaps(
    val maxTotalBytes: Long,
    val maxSegmentAgeMs: Long,
) {
    companion object {
        /** Default retention: 32 MiB total, 72 hours (spec B.3). */
        val DEFAULT: FlightCaps = FlightCaps(MAX_TOTAL_BYTES_DEFAULT, MAX_AGE_MS_DEFAULT)

        /** Owner-raised options the debug screen can pick (spec B.3/B.4). */
        val OWNER_PRESETS: List<FlightCaps> = listOf(
            FlightCaps(32L * 1024 * 1024, 3L * 24 * 3600 * 1000),
            FlightCaps(128L * 1024 * 1024, 7L * 24 * 3600 * 1000),
            FlightCaps(512L * 1024 * 1024, 14L * 24 * 3600 * 1000),
        )

        const val MAX_TOTAL_BYTES_DEFAULT: Long = 32L * 1024 * 1024
        const val MAX_AGE_MS_DEFAULT: Long = 72L * 3600 * 1000

        /** Total-size options: 32 / 128 / 512 MiB. */
        val TOTAL_MIB_OPTIONS: List<Long> = listOf(32L, 128L, 512L)

        /** Retention options in hours: 3 / 7 / 14 days. */
        val AGE_HOURS_OPTIONS: List<Long> = listOf(72L, 7L * 24, 14L * 24)

        /** One segment file holds at most 1 MiB (spec B.3). */
        const val SEGMENT_MAX_BYTES: Int = 1024 * 1024

        /** Saved ANR/tombstone traces together hold at most 8 MiB, counted into the total cap. */
        const val TRACES_MAX_BYTES: Long = 8L * 1024 * 1024

        /** One saved trace is cut at 1 MiB, so one large ANR cannot use up memory or push out the others. */
        const val TRACE_MAX_BYTES: Int = 1024 * 1024
    }
}
