package org.evensteven.phone.ui

sealed class CallPlacementResult {
    data object Placed : CallPlacementResult()
    /** [message] is ready to show. [lineOffline]: the line was not registered at that moment. */
    data class Blocked(val message: String, val lineOffline: Boolean = false) : CallPlacementResult()
}
