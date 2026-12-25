package org.evensteven.phone.ui

/**
 * #1249 F2: armed while a Settings / App-info leave is in flight, so the in-call
 * grant seam invalidates its previous-grant marker on return instead of
 * skipping a revoked interval that happened while away (equal verdicts on both
 * sides of the away interval cannot prove continuity by themselves).
 */
object MicGrantLeaveWatch {

    @Volatile
    private var armed = false

    /** Arm before starting a Settings/App-info intent; consumed on return. */
    fun arm() {
        armed = true
    }

    /** Consume and return whether a Settings/App-info leave was in flight. */
    fun takeArmed(): Boolean {
        val was = armed
        armed = false
        return was
    }
}
