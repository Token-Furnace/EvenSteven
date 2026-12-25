package org.evensteven.phone.sip

import java.io.File
import org.evensteven.phone.model.SipAccount

/**
 * Issue #25: app-side injections an engine adapter needs at construction.
 *
 * Pure JVM on purpose: this module owns the engine-agnostic contract and
 * never sees Android or an engine's own types. Fields an adapter does not
 * need are simply ignored by it; every field is supplied explicitly by the
 * app so no adapter can silently inherit a permissive default.
 *
 * [applicationContext] is an opaque host handle (the Android Application in
 * EvenSteven). Adapters that need platform services cast it at their own
 * boundary; this module never inspects it.
 */
data class SipEngineFactoryContext(
    /** Owner of the constructed engine; fixed for the engine's lifetime. */
    val listener: VoipEngineListener,
    /** Post a callback runnable onto the adapter's main thread. */
    val postToMain: (Runnable) -> Unit,
    /** SOCKS plugin loopback port for a proxy account, or null (refuse). */
    val socksRelayProvider: (SipAccount) -> Int?,
    /** SOCKS+TURN loopback port for a relay-only proxy account, or null (refuse). */
    val socksTurnRelayProvider: (SipAccount) -> Int?,
    /** Bridge relay token for an account, or null when no gate applies. */
    val relayTokenProvider: (SipAccount) -> String?,
    /** Embedded-tailnet relay port for an account, or null (refuse). */
    val embeddedTailscaleRelayProvider: (SipAccount) -> Int?,
    /** Rebind relays after a transport recovery for [SipAccount]. */
    val onTransportRecovery: (SipAccount) -> Unit,
    /** RFC 8599 push contact parameters, or null when no endpoint exists. */
    val pushContactParamsProvider: () -> String?,
    /** Whether the embedded tailnet node is running right now. */
    val embeddedTailscaleRunningProvider: () -> Boolean,
    /**
     * #827: whether a SIM call is merely ringing beside the SIP leg right now
     * (cellular primary phase INCOMING/RINGING). While true the platform owns
     * the communication device for the ringing SIM call; engines must not
     * auto-fight it with dead-comm Bluetooth re-applies. Supplied explicitly by
     * the app like every other field; an adapter that does not need the seam
     * ignores it.
     */
    val cellularCallRingingProvider: () -> Boolean,
    /** App data directory native engines may read/write. */
    val dataDir: File,
    /** Materialize the shared SIP TLS trust bundle before native init. */
    val prepareTrustStore: () -> Unit,
    /** Opaque host handle; see the class KDoc. */
    val applicationContext: Any,
    /** Debug build mirror (BuildConfig.DEBUG) so adapters can enable lab-only behaviour. */
    val debugBuild: Boolean,
    /** F-Droid source-only build mirror (BuildConfig.FDROID_WITHOUT_AMR). */
    val fdroidWithoutAmr: Boolean,
    /** SMS role-proof flavor mirror (BuildConfig.SMS_ROLE_PROOF). */
    val smsRoleProof: Boolean,
    /** Whether [host] is a Tailscale address; injected by the host app. */
    val isTailscaleAddress: (String) -> Boolean,
    /** Materialize the shared SIP TLS trust bundle roots PEM. */
    val sipTrustRoots: () -> String,
    /**
     * Issue #755 REDIRECT: shared engine-neutral diagnostics recorder.
     * Null (the default) means diagnostics are off; engines then record
     * nothing and behave exactly as before.
     */
    val diagnostics: SipDiagnostics? = null,
)
