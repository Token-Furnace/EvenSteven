package org.evensteven.phone.ui

import org.evensteven.phone.model.CallLineId

sealed class CallPlacementResult {
    data object Placed : CallPlacementResult()
    /**
     * [message] is ready to show. [lineOffline]: the line was not registered at that moment.
     * [attemptedLineId]: the line the attempt used (or the effective emergency line
     * when routing rejected before a line could be placed), for the fallback surface.
     */
    data class Blocked(
        val message: String,
        val lineOffline: Boolean = false,
        val attemptedLineId: CallLineId? = null
    ) : CallPlacementResult()
}
