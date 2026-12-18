package org.evensteven.phone.sip

import org.evensteven.phone.model.SipAccount

/**
 * App-side stored-account adapter (#16 slice 5): the pure TURN
 * resolution (input form) lives in :sip-api; this overload keeps the
 * account-facing call shape for :app engines.
 */
internal fun MediaRelayGuard.resolveTurn(account: SipAccount): MediaRelayGuard.TurnResult =
    resolveTurn(
        MediaRelayGuard.TurnRelayInput(
            host = account.turnRelayHost,
            port = account.turnRelayPort,
            username = account.turnRelayUsername,
            realm = account.turnRelayRealm,
        )
    )
