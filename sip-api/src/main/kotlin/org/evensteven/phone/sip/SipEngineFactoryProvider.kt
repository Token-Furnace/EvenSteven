package org.evensteven.phone.sip

/**
 * Issue #25: one SIP engine adapter registered for discovery.
 *
 * The app discovers providers with [java.util.ServiceLoader] from
 * `META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider`
 * instead of naming adapter classes directly, so an engine-free build can
 * omit every adapter module and still compile the same application class.
 * Each implementation must have a public no-argument constructor (the
 * ServiceLoader requirement) and must not start native code in it: engine
 * initialization stays behind [create], where the registry's fail-closed
 * error handling applies.
 *
 * Return exactly one [SipEngine] for the requested [SipEngineKind], or
 * throw: the registry turns a throw into a sanitized failure and never
 * falls back to another engine.
 */
interface SipEngineFactoryProvider {
    /** Engine this provider constructs. One provider per kind per build. */
    val kind: SipEngineKind

    /** Construct the adapter for [kind] using the app-supplied [context]. */
    fun create(context: SipEngineFactoryContext): SipEngine
}
