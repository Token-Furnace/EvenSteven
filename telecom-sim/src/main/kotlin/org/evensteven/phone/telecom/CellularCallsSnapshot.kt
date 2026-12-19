package org.evensteven.phone.telecom

import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo

/**
 * Snapshot of the cellular call leg pair exposed to the coordinator/UI
 * via CellularCallManager.snapshot (#17 slice 12, moved from :app).
 */
data class CellularCallsSnapshot(
    val primary: UnifiedCallInfo? = null,
    val secondary: SecondaryCallInfo? = null
)
