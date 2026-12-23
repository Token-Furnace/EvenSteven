package org.evensteven.phone.service

import org.evensteven.phone.data.CaptionsEngineStatus

/**
 * Runtime ML Kit availability per mode (#834 defect A): what the device's
 * `checkStatus` actually answered, mirroring [CaptionsEngineStatus].
 *
 * The main-source UI reads this, never a Google type: the mlkit source tree
 * implements [mlKitModeAvailability], the stub twin reports [UNKNOWN] for both
 * modes (no ML Kit in that build). [UNKNOWN] is never treated as available.
 */
data class MlKitModeAvailability(
    val basic: CaptionsEngineStatus,
    val advanced: CaptionsEngineStatus,
) {
    companion object {
        val UNKNOWN = MlKitModeAvailability(
            basic = CaptionsEngineStatus.UNKNOWN,
            advanced = CaptionsEngineStatus.UNKNOWN,
        )
    }
}
