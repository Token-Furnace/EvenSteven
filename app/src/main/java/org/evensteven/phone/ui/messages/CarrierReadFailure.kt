package org.evensteven.phone.ui.messages

/** #1509 state4 cause: what the carrier read actually hit. */
sealed class CarrierReadFailure {
    object AccessOff : CarrierReadFailure()
    object TimeLimit : CarrierReadFailure()
    object NoReason : CarrierReadFailure()
    data class AndroidError(val error: String) : CarrierReadFailure()
}

/** #1509 chosen time limit per load attempt (owner reports it): 120 s. */
const val CARRIER_READ_TIME_LIMIT_MS = 120_000L
