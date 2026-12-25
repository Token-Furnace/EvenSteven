package org.evensteven.phone.rcseam

// Play-variant stub (#remote-removal): indicator state model with no sessions.
data class RcIndicatorState(
    val isEnabled: Boolean = false,
    val activeSessionCount: Int = 0,
    val activeTransports: Set<Any> = emptySet(),
    val lastRequestMs: Long? = null,
) {
    val indicatorRequired: Boolean get() = isEnabled

    companion object {
        val INITIAL: RcIndicatorState = RcIndicatorState()
    }
}
