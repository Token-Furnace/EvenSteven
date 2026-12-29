package org.evensteven.phone.service

import org.evensteven.phone.model.withoutInventedSip
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.RegistrationState

/** Pure busy/usable/message gate checks for SIP calls and accounts. */
object SipCallGuards {

    fun isBusyForOutgoing(sipActiveExists: Boolean, pendingCountAfterPrune: Int): Boolean =
        sipActiveExists || pendingCountAfterPrune > 0

    /**
     * #449: an incoming SIP call is busy when any SIP leg OR any live cellular
     * leg exists. The cross-transport flag defaults to false so single-transport
     * call sites keep their exact behaviour.
     */
    fun isBusyForIncoming(sipActiveExists: Boolean, crossTransportActiveExists: Boolean = false): Boolean =
        sipActiveExists || crossTransportActiveExists

    fun accountUsableForOutgoing(accountEnabled: Boolean?): Boolean = accountEnabled == true

    fun canAcceptIncoming(accountId: String?, enabled: Boolean): Boolean =
        !accountId.isNullOrBlank() && enabled

    sealed interface MessageAccountGate {
        data object Ok : MessageAccountGate
        data object Missing : MessageAccountGate
        data object Disabled : MessageAccountGate
        data class NotOnline(val state: RegistrationState, val detail: String) : MessageAccountGate
    }

    fun gateForMessage(
        accountExists: Boolean,
        accountEnabled: Boolean,
        status: AccountStatus?
    ): MessageAccountGate = when {
        !accountExists -> MessageAccountGate.Missing
        !accountEnabled -> MessageAccountGate.Disabled
        status?.state != RegistrationState.REGISTERED ->
            MessageAccountGate.NotOnline(
                state = status?.state ?: RegistrationState.UNREGISTERED,
                detail = status?.detail.orEmpty()
            )
        else -> MessageAccountGate.Ok
    }

    /**
     * Raw line under a "text not sent" message (#864): the account state, then
     * the registration detail as reported, minus a code no server sent.
     */
    fun rawAccountState(state: RegistrationState, detail: String?): String {
        val shown = withoutInventedSip(detail.orEmpty())
        return if (shown.isBlank()) state.name else "${state.name}: $shown"
    }
}

// Top-level alias for the nested sealed interface (same underlying type).
typealias MessageAccountGate = SipCallGuards.MessageAccountGate
