package org.evensteven.phone.sip

import org.evensteven.phone.model.SipAccount

/**
 * Identity URI for display and tests (issue #51): descriptor identity
 * host (scheme/embedded-port stripped, IPv6 bracketed). App-side
 * extension by design — the model must not depend on this descriptor so
 * `SipAccount` can move to `:core-model` (#11/#16, arch-core design).
 * Production engine identity building uses `SignalingRoute.Spec`
 * directly (Linphone `linphoneIdentityUri`, Baresip `toNative`); this
 * rendering serves display/test call sites only. Refused routes keep
 * the legacy raw rendering via [identityHostBracketedOrRaw] (now in
 * :sip-api, #21 slice 2, along with the stored-account adapters).
 */
val SipAccount.sipUri: String
    get() = "sip:$cleanUser@${identityHostBracketedOrRaw()}"
