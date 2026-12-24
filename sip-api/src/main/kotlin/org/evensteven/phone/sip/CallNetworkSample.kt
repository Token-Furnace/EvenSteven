package org.evensteven.phone.sip

/** Primary transport of the default network (the one an unbound socket uses). */
enum class NetworkTransport { WIFI, CELLULAR, OTHER, NONE }

/** Cellular radio type as shown to the user; speed is never inferred from it. */
enum class CellularType { LTE, NR, OTHER }

/**
 * One second of network readings during a call (#819 telemetry 3).
 *
 * Privacy contract: this type deliberately has no field for a network name,
 * access point address, IP address, operator name or cell identity, and the
 * reader must never ask for location permission to fill it. A reading that
 * could not be obtained stays null ("unknown") — never a fabricated 0.
 *
 * [frozen] marks a value read while the display was off: Android stops
 * updating Wi-Fi polls and telephony signal strengths then, so the figure is
 * the last known one, not a fresh measurement. Freshness is per-reading
 * family in reality; the sample carries the one flag the acceptance tests
 * pin (display-off cellular reads are frozen) and readers set it when the
 * display is not interactive.
 */
data class CallNetworkSample(
    val transport: NetworkTransport,
    val vpn: Boolean = false,
    /** Null = Android has not reported validation either way yet. */
    val validated: Boolean? = null,
    val blocked: Boolean = false,
    /** Cumulative default-network switches seen since the call started. */
    val defaultNetworkChanges: Int = 0,
    /** Wi-Fi RSSI in dBm; null when not on Wi-Fi or unreadable. Never 0-as-data. */
    val wifiDbm: Int? = null,
    /** Wi-Fi channel frequency in MHz; null when unknown. Band derives from it. */
    val wifiFrequencyMhz: Int? = null,
    val wifiTxLinkMbps: Int? = null,
    val wifiRxLinkMbps: Int? = null,
    /** Android signal level 0..4; null when unknown. */
    val cellularLevel: Int? = null,
    /** LTE RSRP / NR SS-RSRP in dBm; null when unknown. */
    val cellularDbm: Int? = null,
    val cellularType: CellularType? = null,
    val frozen: Boolean = false,
) {
    /**
     * Compact `key=value`-safe encoding for [CallQualitySummary.encode]:
     * fields joined by '.', samples by ','. Null reads encode '-'.
     * Kept in step with [decode] below; unknown future tokens decode
     * leniently (missing/garbled numeric fields become null, never 0).
     */
    fun encode(): String {
        fun b(v: Boolean?) = when (v) {
            true -> "1"
            false -> "0"
            null -> "-"
        }
        fun n(v: Int?) = v?.toString() ?: "-"
        val t = when (transport) {
            NetworkTransport.WIFI -> "W"
            NetworkTransport.CELLULAR -> "C"
            NetworkTransport.OTHER -> "O"
            NetworkTransport.NONE -> "N"
        }
        val c = when (cellularType) {
            CellularType.LTE -> "L"
            CellularType.NR -> "R"
            CellularType.OTHER -> "X"
            null -> "-"
        }
        return listOf(
            t, b(vpn), b(validated), b(blocked), defaultNetworkChanges.toString(),
            n(wifiDbm), n(wifiFrequencyMhz), n(wifiTxLinkMbps), n(wifiRxLinkMbps),
            n(cellularLevel), n(cellularDbm), c, b(frozen),
        ).joinToString(".")
    }

    companion object {
        /** Wi-Fi band token from a channel frequency; "unknown" when absent/out-of-band. */
        fun wifiBand(frequencyMhz: Int?): String = when {
            frequencyMhz == null -> "unknown"
            frequencyMhz in 2400..2500 -> "2.4GHz"
            frequencyMhz in 4900..6000 -> "5GHz"
            frequencyMhz in 5925..7125 -> "6GHz"
            else -> "unknown"
        }

        /** Inverse of [encode]; null on a token that does not parse at all. */
        fun decode(raw: String): CallNetworkSample? {
            val p = raw.split('.')
            if (p.size != 13) return null
            fun b(s: String): Boolean? = when (s) {
                "1" -> true
                "0" -> false
                else -> null
            }
            fun n(s: String): Int? = if (s == "-") null else s.toIntOrNull()
            val transport = when (p[0]) {
                "W" -> NetworkTransport.WIFI
                "C" -> NetworkTransport.CELLULAR
                "O" -> NetworkTransport.OTHER
                "N" -> NetworkTransport.NONE
                else -> return null
            }
            return CallNetworkSample(
                transport = transport,
                vpn = b(p[1]) == true,
                validated = b(p[2]),
                blocked = b(p[3]) == true,
                defaultNetworkChanges = p[4].toIntOrNull() ?: 0,
                wifiDbm = n(p[5]),
                wifiFrequencyMhz = n(p[6]),
                wifiTxLinkMbps = n(p[7]),
                wifiRxLinkMbps = n(p[8]),
                cellularLevel = n(p[9]),
                cellularDbm = n(p[10]),
                cellularType = when (p[11]) {
                    "L" -> CellularType.LTE
                    "R" -> CellularType.NR
                    "X" -> CellularType.OTHER
                    else -> null
                },
                frozen = b(p[12]) == true,
            )
        }
    }
}
