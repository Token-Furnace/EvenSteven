package org.evensteven.phone.sip

import org.evensteven.phone.model.SipAccount

/**
 * App-side stored-account adapters (#16 slice 2): the pure descriptor
 * ([SignalingRouteInput] / [SignalingRoute.resolve] input form) lives in
 * :sip-api; these overloads keep the account-facing call shape for :app
 * engines without making :sip-api depend on the app's SipAccount store type
 * beyond :core-model.
 */
internal fun SignalingRoute.resolve(account: SipAccount): SignalingRoute.Result =
    resolve(account.toSignalingRouteInput())

internal fun SignalingRoute.droppedOrClampedFields(
    account: SipAccount,
    engineKind: SipEngineKind,
): Set<String> = droppedOrClampedFields(account.toSignalingRouteInput(), engineKind)

/**
 * Descriptor identity host in URI form for target expansion and display
 * (issue #51): bracketed for IPv6 literals, scheme/port stripped from the
 * stored domain. Falls back to the raw trimmed domain for refused routes
 * (which engine gates reject before use) so display paths never crash.
 */
internal fun SipAccount.identityHostBracketedOrRaw(): String =
    (SignalingRoute.resolve(this) as? SignalingRoute.Spec)?.identityHostBracketed ?: domain.trim()

/**
 * Identity URI for display and tests (issue #51): descriptor identity
 * host (scheme/embedded-port stripped, IPv6 bracketed). App-side
 * extension by design — the model must not depend on this descriptor so
 * `SipAccount` can move to `:core-model` (#11/#16, arch-core design).
 * Production engine identity building uses `SignalingRoute.Spec`
 * directly (Linphone `linphoneIdentityUri`, Baresip `toNative`); this
 * rendering serves display/test call sites only. Refused routes keep
 * the legacy raw rendering via [identityHostBracketedOrRaw].
 */
val SipAccount.sipUri: String
    get() = "sip:$cleanUser@${identityHostBracketedOrRaw()}"

/**
 * Stored-account adapter: always carries the stored `port` field value.
 * The stored signaling-proxy password is deliberately not passed: passwords
 * stay out of the pure descriptor (issue #52).
 */
internal fun SipAccount.toSignalingRouteInput() = SignalingRouteInput(
    domain = domain,
    port = port,
    outboundProxy = outboundProxy,
    signalingProxyType = signalingProxyType,
    signalingProxyHost = signalingProxyHost,
    signalingProxyPort = signalingProxyPort,
    signalingProxyUsername = signalingProxyUsername,
    signalingProxyAuthRequired = signalingProxyAuthRequired,
    transport = transport,
    useEmbeddedTailscale = useEmbeddedTailscale,
    registerExpirySec = registerExpirySec,
    keepAliveIntervalSec = keepAliveIntervalSec,
    displayName = displayName,
)
