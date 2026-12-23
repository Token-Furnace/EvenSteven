package org.evensteven.phone.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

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
}
