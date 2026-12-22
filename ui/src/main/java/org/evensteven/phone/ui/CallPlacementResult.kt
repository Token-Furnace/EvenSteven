package org.evensteven.phone.ui

sealed class CallPlacementResult {
    data object Placed : CallPlacementResult()
    data class Blocked(val message: String) : CallPlacementResult()
}
