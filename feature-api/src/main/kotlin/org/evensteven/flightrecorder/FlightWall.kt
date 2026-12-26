package org.evensteven.flightrecorder

/**
 * UTC wall-clock formatting for the `wall` field (issue #744 slice 1, spec B.2).
 *
 * ISO-8601 UTC with milliseconds, always exactly three fraction digits and a
 * trailing `Z`, e.g. `2026-12-20T17:05:23.412Z`. Hand-rolled civil-date math so
 * the pure core keeps zero dependencies (no `java.time` on old Android levels,
 * no third-party library at runtime).
 */
object FlightWall {

    /** Formats [epochMs] (milliseconds since 1970-01-01T00:00:00Z) per spec B.2. */
    fun formatUtcMs(epochMs: Long): String {
        val days = floorDiv(epochMs, MILLIS_PER_DAY)
        val msOfDay = floorMod(epochMs, MILLIS_PER_DAY)
        val secs = msOfDay / 1000L
        val millis = msOfDay - secs * 1000L
        val (year, month, day) = civilFromDays(days.toInt())
        val hour = (secs / 3600L).toInt()
        val minute = ((secs / 60L) % 60L).toInt()
        val second = (secs % 60L).toInt()
        return buildString(24) {
            append(pad4(year))
            append('-')
            append(pad2(month))
            append('-')
            append(pad2(day))
            append('T')
            append(pad2(hour))
            append(':')
            append(pad2(minute))
            append(':')
            append(pad2(second))
            append('.')
            append(pad3(millis.toInt()))
            append('Z')
        }
    }

    private fun civilFromDays(days: Int): Triple<Int, Int, Int> {
        var z = days + 719468L
        val era = floorDiv(z, 146097L)
        val doe = z - era * 146097L // [0, 146096]
        val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L // [0, 399]
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L) // [0, 365]
        val mp = (5L * doy + 2L) / 153L // [0, 11]
        val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
        val m = (if (mp < 10L) mp + 3L else mp - 9L).toInt()
        val y = (yoe + era * 400L + if (m <= 2) 1L else 0L).toInt()
        return Triple(y, m, d)
    }

    private fun pad2(v: Int): String = if (v in 0..9) "0$v" else v.toString()

    private fun pad3(v: Int): String =
        if (v < 10) "00$v" else if (v < 100) "0$v" else v.toString()

    private fun pad4(v: Int): String =
        when {
            v < 0 -> "-" + pad4(-v)
            v < 10 -> "000$v"
            v < 100 -> "00$v"
            v < 1000 -> "0$v"
            else -> v.toString()
        }

    private fun floorDiv(a: Long, b: Long): Long {
        var q = a / b
        if (a % b != 0L && (a xor b) < 0) q--
        return q
    }

    private fun floorMod(a: Long, b: Long): Long {
        val r = a % b
        return if (r < 0) r + kotlin.math.abs(b) else r
    }

    private const val MILLIS_PER_DAY: Long = 86400000L
}
