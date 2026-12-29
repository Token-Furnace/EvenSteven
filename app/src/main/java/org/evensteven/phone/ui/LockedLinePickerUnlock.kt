package org.evensteven.phone.ui

import org.evensteven.phone.service.UnifiedCallCoordinator.SelectPhoneAccountRequest

/**
 * #895: another app placed a call that needs a SIM choice while the phone is
 * locked. The question is behind the lock screen, so ask to unlock, once per
 * request. The app itself never becomes visible over the lock screen: that would
 * show call history and messages.
 *
 * Main thread only. The Android calls are passed in so this can be unit tested.
 */
internal class LockedLinePickerUnlock(
    private val pending: () -> SelectPhoneAccountRequest?,
    private val isLocked: () -> Boolean,
    private val setTurnScreenOn: (Boolean) -> Unit,
    /** Asks to unlock; the argument is called with true once unlocked, false when cancelled or failed. */
    private val requestUnlock: (onEnded: (Boolean) -> Unit) -> Unit,
    private val dismiss: (SelectPhoneAccountRequest) -> Unit,
) {
    fun askIfNeeded() {
        val request = pending() ?: return
        if (request.unlockAsked || !isLocked()) return
        request.unlockAsked = true
        // KeyguardManager.requestDismissKeyguard: "If the value set for the Activity
        // attr turnScreenOn is true, the screen will turn on when the keyguard is
        // dismissed." It must be set before asking, and is taken back afterwards.
        setTurnScreenOn(true)
        requestUnlock { unlocked ->
            setTurnScreenOn(false)
            // Cancelled or failed: end the call, nothing is dialled. If the phone was
            // unlocked some other way meanwhile, the question is visible and stays.
            if (!unlocked && isLocked()) dismiss(request)
        }
    }
}
