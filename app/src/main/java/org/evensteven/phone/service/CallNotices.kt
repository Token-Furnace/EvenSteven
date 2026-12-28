package org.evensteven.phone.service

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.isFailureClass

/**
 * #750: the one place that shows a refused or failed call outside the call
 * screen. While the call screen is visible its inline banner owns the notice; a
 * notice still pending when that screen goes away is shown here, so none waits
 * to reappear on a later call. The dialpad consumes its own refusals first.
 */
object CallNotices {
    /** Last message shown here; instrumented tests read it. */
    val lastShown = MutableStateFlow<String?>(null)

    suspend fun relay(
        errors: StateFlow<UnifiedCallCoordinator.StrictErrorState?>,
        callScreenVisible: StateFlow<Boolean>,
        consume: () -> Unit,
        show: (String) -> Unit,
    ) {
        combine(errors, callScreenVisible) { error, visible -> error.takeUnless { visible } }
            .collect { pending ->
                // Re-read: the caller may have consumed it since it was emitted.
                if (pending != null && errors.value === pending && !callScreenVisible.value) {
                    consume()
                    lastShown.value = pending.message
                    show(pending.message)
                }
            }
    }

    /**
     * #833: a failed call normally shows in the failure dialog of the main or
     * call screen. A call placed from another app returns there when it ends,
     * so with neither screen up for [settleMs] the failure is shown here and
     * consumed. The delay covers the call screen closing onto the main screen.
     * A dialog the main screen already showed stays its own until dismissed, and
     * so does one on the call screen of a call that still goes on. During a call
     * the main screen holds its dialog, and the call screen may hold its banner:
     * a failure held back like that does not count as shown.
     * While a notice could not be seen ([canShow] is false) the failure stays
     * pending, so the next screen still shows its dialog; past
     * [SETTLE_LOCK_BOUND_MS] of that wait it is surfaced on the lock screen
     * through [showLocked] instead of being held silently, still unconsumed.
     */
    suspend fun relayFailures(
        failures: StateFlow<CauseChain?>,
        mainScreens: StateFlow<Int>,
        callScreenVisible: StateFlow<Boolean>,
        callLive: Flow<Boolean>,
        callScreenBanner: StateFlow<CauseChain?>,
        canShow: () -> Boolean,
        consume: () -> Unit,
        show: (CauseChain) -> Unit,
        showLocked: (CauseChain) -> Unit = {},
        settleMs: Long = SCREEN_SETTLE_MS,
    ) {
        var shownInDialog: CauseChain? = null
        var shownOnCallScreen: CauseChain? = null
        var shownLockedNotice: CauseChain? = null
        combine(failures, mainScreens, callScreenVisible, callLive, callScreenBanner) { failure, main, inCall, live, banner ->
            FailureView(
                failure = failure.takeIf(::isFailureClass),
                main = main > 0,
                inCall = inCall,
                callLive = live,
                bannerShows = failure != null && failure === banner,
            )
        }.distinctUntilChanged().collectLatest { (failure, main, inCall, live, bannerShows) ->
            if (failure == null || failure === shownInDialog) return@collectLatest
            delay(settleMs)
            if (inCall) {
                // Not final: this screen closes by itself when its call ends.
                if (bannerShows) shownOnCallScreen = failure
                return@collectLatest
            }
            if ((main && !live) || (live && failure === shownOnCallScreen)) {
                shownInDialog = failure
                return@collectLatest
            }
            if (main) return@collectLatest // The dialog opens when the call ends.
            // #486: while the display is dark or locked no toast can be seen, so
            // the wait is bounded; past it the failure is surfaced on the lock
            // screen instead of being held silently, still unconsumed.
            val lockDeadline = System.currentTimeMillis() + SETTLE_LOCK_BOUND_MS
            while (!canShow()) {
                if (System.currentTimeMillis() >= lockDeadline) {
                    if (failure !== shownLockedNotice) {
                        showLocked(failure)
                        shownLockedNotice = failure
                    }
                    return@collectLatest
                }
                delay(settleMs)
            }
            if (failures.value === failure) {
                consume()
                show(failure)
            }
        }
    }

    private data class FailureView(
        val failure: CauseChain?,
        val main: Boolean,
        val inCall: Boolean,
        val callLive: Boolean,
        val bannerShows: Boolean,
    )

    private const val SCREEN_SETTLE_MS = 1_000L
    /** #486: how long a failure waits for a display that can show a toast. */
    private const val SETTLE_LOCK_BOUND_MS = 10_000L
}
