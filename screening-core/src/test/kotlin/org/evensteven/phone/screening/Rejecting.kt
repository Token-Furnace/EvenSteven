package org.evensteven.phone.screening

/** Refuses the callers of [rules] on every line; the other rules do nothing, except that a country choice refuses. */
internal fun rejecting(vararg rules: CallRule) = ScreeningActions(
    mapOf(
        ScreeningActions.ALL_LINES to listOf(CallRule.HIDDEN, CallRule.NOT_CONTACT, CallRule.SCAM_CODE)
            .associateWith { if (it in rules) CallAction.REJECT else CallAction.OFF } +
            (CallRule.COUNTRY to CallAction.REJECT)
    )
)
