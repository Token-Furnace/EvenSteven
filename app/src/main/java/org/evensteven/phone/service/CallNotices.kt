package org.evensteven.phone.service

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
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
     * A dialog the main screen already showed stays its own until dismissed.
     */
    suspend fun relayFailures(
        failures: StateFlow<CauseChain?>,
        mainScreens: StateFlow<Int>,
        callScreenVisible: StateFlow<Boolean>,
        displayOn: () -> Boolean,
        consume: () -> Unit,
        show: (CauseChain) -> Unit,
        settleMs: Long = SCREEN_SETTLE_MS,
    ) {
        var shownInDialog: CauseChain? = null
        combine(failures, mainScreens, callScreenVisible) { failure, main, inCall ->
            Triple(failure.takeIf(::isFailureClass), main > 0, inCall)
        }.collectLatest { (failure, main, inCall) ->
            if (failure == null || failure === shownInDialog) return@collectLatest
            if (inCall && !main) return@collectLatest
            delay(settleMs)
            if (main) {
                shownInDialog = failure
                return@collectLatest
            }
            // A toast on a dark display would be lost.
            while (!displayOn()) delay(settleMs)
            if (failures.value === failure) {
                consume()
                show(failure)
            }
        }
    }

    private const val SCREEN_SETTLE_MS = 1_000L
}
