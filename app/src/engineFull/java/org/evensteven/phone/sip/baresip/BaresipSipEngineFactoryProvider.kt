package org.evensteven.phone.sip.baresip

import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineFactoryContext
import org.evensteven.phone.sip.SipEngineFactoryProvider
import org.evensteven.phone.sip.SipEngineKind

/**
 * Issue #25: baresip adapter discovered through ServiceLoader.
 *
 * Registered in `META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider`.
 * Construction stays fail-closed exactly as before: the native library loads
 * lazily at engine initialize, and a build without the staged pinned
 * libbaresip surfaces the registry's localized unavailable error with no
 * fallback to another engine.
 */
class BaresipSipEngineFactoryProvider : SipEngineFactoryProvider {

    override val kind: SipEngineKind = SipEngineKind.BARESIP

    override fun create(context: SipEngineFactoryContext): SipEngine =
        BaresipSipEngine(
            // Tap decorator outermost: it owns the PCM pull drain and
            // delegates every other operation down the existing chain.
            port = NativeBaresipTapPort(NativeBaresipDialogPort(NativeBaresipPort())),
            listener = context.listener,
            // Issue #45 F2 delivery confinement: native events must land on
            // the main thread via this poster, never inline on the baresip
            // loop thread.
            eventPoster = context.postToMain,
            diagnostics = context.diagnostics,
            socksRelayProvider = context.socksRelayProvider,
            socksTurnRelayProvider = context.socksTurnRelayProvider,
            pushContactParamsProvider = context.pushContactParamsProvider,
            monOffAtCreation = context.monOff,
            // Same root list as the full engine build: the shim reads
            // <dataDir>/sip-trust/roots.pem, written by the shared trust store.
            nativeConfig = {
                context.prepareTrustStore()
                BaresipNativePort.Config(dataDir = context.dataDir.absolutePath)
            },
        )
}
